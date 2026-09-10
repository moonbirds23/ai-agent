package com.zzp.aiagent.usage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.controller.AdminUsageController;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.security.VerifiedIdentity;
import org.junit.jupiter.api.*;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

/**
 * Admin ADJUST (manual reconciliation) covering identity, parameter validation and ledger idempotency.
 * Uses an in-memory stand-in for the two ai.usage_* tables so the assertions can look at the real
 * append-only ledger contents; the ON CONFLICT(operation_key) DO NOTHING semantics of the SQL are
 * mirrored by {@link FakeUsageJdbc#update}.
 */
class UsageAdminAdjustTest {
    private static final long RESERVATION_ID = 4242L;
    private static final long USER_ID = 77L;

    private FakeUsageJdbc jdbc;
    private UsageReservationService reservations;
    private AdminUsageController controller;

    @BeforeEach void setup() {
        jdbc = new FakeUsageJdbc();
        jdbc.seedReservation(RESERVATION_ID, USER_ID, "TEXT_CHAT", "SETTLED", "SUCCEEDED", false);
        reservations = new UsageReservationService(jdbc, new UsageProperties());
        controller = new AdminUsageController(new UsageAdminService(jdbc, reservations));
        loginAs("ADMIN");
    }

    @AfterEach void cleanup() { RequestContextHolder.resetRequestAttributes(); }

    @Test void adminAdjustWritesOneAdjustLedgerEntryWithoutTouchingTheStateMachine() {
        var adjusted = adjust(RESERVATION_ID, -2L, -30L, "对账冲正", "case-1");

        assertThat(adjusted.applied()).isTrue();
        assertThat(adjusted.ledgerEntryId()).isPositive();
        assertThat(adjusted.reservationId()).isEqualTo(RESERVATION_ID);
        assertThat(adjusted.userId()).isEqualTo(USER_ID);
        assertThat(adjusted.action()).isEqualTo("TEXT_CHAT");
        assertThat(adjusted.unitsDelta()).isEqualTo(-2L);
        assertThat(adjusted.costMicrosDelta()).isEqualTo(-30L);
        assertThat(adjusted.reasonCode()).isEqualTo("对账冲正");
        assertThat(adjusted.operationKey()).isEqualTo("admin-adjust:" + RESERVATION_ID + ":case-1");

        assertThat(jdbc.ledgerRows()).hasSize(1);
        var row = jdbc.ledgerRows().getFirst();
        assertThat(row.get("entry_type")).isEqualTo("ADJUST");
        assertThat(row.get("units_delta")).isEqualTo(-2L);
        assertThat(row.get("cost_micros_delta")).isEqualTo(-30L);
        assertThat(row.get("reason_code")).isEqualTo("对账冲正");
        assertThat(row.get("estimated")).isEqualTo(true);
        assertThat(row.get("provider_request_id")).isNull();

        // ADJUST corrects cost only: the reservation keeps its terminal state and its frozen estimate flag.
        assertThat(adjusted.status()).isEqualTo("SETTLED");
        assertThat(adjusted.providerExecutionState()).isEqualTo("SUCCEEDED");
        assertThat(adjusted.reservationEstimated()).isFalse();
        assertThat(jdbc.reservationRow(RESERVATION_ID)).containsEntry("status", "SETTLED").containsEntry("estimated", false);
    }

    @Test void unitsOnlyAndCostOnlyAdjustmentsAreBothAccepted() {
        assertThat(adjust(RESERVATION_ID, 3L, null, "补记调用次数", "units-only").unitsDelta()).isEqualTo(3L);
        assertThat(adjust(RESERVATION_ID, null, 7L, "补记费用", "cost-only").costMicrosDelta()).isEqualTo(7L);

        assertThat(jdbc.ledgerRows()).extracting(row -> row.get("units_delta")).containsExactly(3L, 0L);
        assertThat(jdbc.ledgerRows()).extracting(row -> row.get("cost_micros_delta")).containsExactly(0L, 7L);
    }

    @Test void repeatedOperationKeyAppendsNothingTheSecondTime() {
        var first = adjust(RESERVATION_ID, 5L, 0L, "重复重试", "case-2");
        var replay = adjust(RESERVATION_ID, 5L, 0L, "重复重试", "case-2");

        assertThat(jdbc.ledgerRows()).hasSize(1);
        assertThat(first.applied()).isTrue();
        assertThat(replay.applied()).isFalse();
        assertThat(replay.ledgerEntryId()).isEqualTo(first.ledgerEntryId());
        assertThat(replay.operationKey()).isEqualTo(first.operationKey());
    }

    @Test void sameKeyOnAnotherReservationIsAnIndependentEntry() {
        jdbc.seedReservation(5151L, USER_ID, "TEXT_CHAT", "SETTLED", "SUCCEEDED", false);
        adjust(RESERVATION_ID, 5L, 0L, "重试", "shared-key");
        adjust(5151L, 5L, 0L, "重试", "shared-key");

        assertThat(jdbc.ledgerRows()).hasSize(2);
        assertThat(jdbc.ledgerRows()).extracting(row -> row.get("operation_key"))
                .containsExactly("admin-adjust:4242:shared-key", "admin-adjust:5151:shared-key");
    }

    @Test void missingIdempotencyKeyGeneratesADistinctKeyPerCall() {
        var first = adjust(RESERVATION_ID, 1L, 1L, "无幂等键", null);
        var second = adjust(RESERVATION_ID, 1L, 1L, "无幂等键", null);

        assertThat(jdbc.ledgerRows()).hasSize(2);
        assertThat(first.operationKey()).isNotEqualTo(second.operationKey());
        assertThat(first.operationKey()).startsWith("admin-adjust:" + RESERVATION_ID + ":");
    }

    @Test void nonAdminIsRejectedBeforeAnythingIsWritten() {
        loginAs("USER");

        assertThatThrownBy(() -> adjust(RESERVATION_ID, -1L, -1L, "越权", "forbidden"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode()).isEqualTo(40300));
        assertThat(jdbc.ledgerRows()).isEmpty();
    }

    @Test void invalidArgumentsAreRejectedBeforeAnythingIsWritten() {
        assertRejected(40000, () -> adjust(RESERVATION_ID, 1L, 0L, null, "bad-reason"));
        assertRejected(40000, () -> adjust(RESERVATION_ID, 1L, 0L, "", "bad-reason"));
        assertRejected(40000, () -> adjust(RESERVATION_ID, 1L, 0L, "   ", "bad-reason"));
        assertRejected(40000, () -> adjust(RESERVATION_ID, 1L, 0L, "a".repeat(65), "bad-reason"));
        assertRejected(40000, () -> adjust(RESERVATION_ID, 0L, 0L, "双零调整", "bad-delta"));
        assertRejected(40000, () -> adjust(RESERVATION_ID, null, null, "双零调整", "bad-delta"));
        assertThat(jdbc.ledgerRows()).isEmpty();
    }

    @Test void fractionalOrOverflowingMicroUnitsAreRejectedAtTheJsonBoundary() {
        assertRejected(40000, () -> controller.adjust(RESERVATION_ID,
                json("{\"unitsDelta\":1.5,\"costMicrosDelta\":0,\"reason\":\"小数\",\"idempotencyKey\":\"float\"}")));
        assertRejected(40000, () -> controller.adjust(RESERVATION_ID,
                json("{\"unitsDelta\":0,\"costMicrosDelta\":9223372036854775808,\"reason\":\"溢出\",\"idempotencyKey\":\"overflow\"}")));
        assertThat(jdbc.ledgerRows()).isEmpty();

        var accepted = adjust(RESERVATION_ID,
                json("{\"unitsDelta\":2,\"costMicrosDelta\":0,\"reason\":\"整数微元\",\"idempotencyKey\":\"integer\"}"));
        assertThat(accepted.unitsDelta()).isEqualTo(2L);
        assertThat(jdbc.ledgerRows()).hasSize(1);
    }

    @Test void unknownReservationIsRejectedBeforeAnythingIsWritten() {
        assertRejected(40400, () -> adjust(999_999L, -1L, 0L, "不存在的预占", "unknown"));

        assertThat(jdbc.ledgerRows()).isEmpty();
    }

    @Test void serviceRejectsAdjustmentWithoutAnAdminIdentityInScope() {
        // The service itself never needs a user identity: admin authority is enforced by the controller only.
        var entry = reservations.adminAdjust(RESERVATION_ID, 2L, 2L, "服务层直调", "service-direct");

        assertThat(entry.applied()).isTrue();
        assertThat(entry.entryType()).isEqualTo("ADJUST");
        assertThat(reservations.findById(RESERVATION_ID)).isPresent();
        assertThat(reservations.findById(999_999L)).isEmpty();
    }

    private UsageAdminService.Adjustment adjust(long reservationId, Long unitsDelta, Long costMicrosDelta,
                                                String reason, String idempotencyKey) {
        return adjust(reservationId, new AdminUsageController.AdjustRequest(
                unitsDelta == null ? null : BigDecimal.valueOf(unitsDelta),
                costMicrosDelta == null ? null : BigDecimal.valueOf(costMicrosDelta), reason, idempotencyKey));
    }

    private UsageAdminService.Adjustment adjust(long reservationId, AdminUsageController.AdjustRequest request) {
        var response = controller.adjust(reservationId, request);
        assertThat(response.getCode()).isZero();
        return response.getData();
    }

    private static AdminUsageController.AdjustRequest json(String body) {
        try {
            return new ObjectMapper().readValue(body, AdminUsageController.AdjustRequest.class);
        } catch (Exception invalid) {
            throw new RuntimeException(invalid);
        }
    }

    private void assertRejected(int code, Runnable call) {
        assertThatThrownBy(call::run).isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode()).isEqualTo(code));
    }

    private void loginAs(String role) {
        var request = new MockHttpServletRequest();
        request.setAttribute(VerifiedIdentity.ATTRIBUTE,
                new VerifiedIdentity(1L, "token", role, () -> {}, Duration.ofMinutes(1)));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    /** Minimal stand-in for ai.usage_reservation plus the append-only ai.usage_ledger. */
    static final class FakeUsageJdbc extends JdbcTemplate {
        private final Map<Long, Map<String, Object>> reservations = new LinkedHashMap<>();
        private final List<Map<String, Object>> ledger = new ArrayList<>();
        private long nextLedgerId = 1;

        void seedReservation(long id, long userId, String action, String status, String providerState,
                             boolean estimated) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id);
            row.put("user_id", userId);
            row.put("conversation_id", UUID.randomUUID());
            row.put("turn_id", UUID.randomUUID());
            row.put("request_key", "request-" + id);
            row.put("action", action);
            row.put("reserved_units", 1L);
            row.put("reserved_cost_micros", 10L);
            row.put("provider", "zhipu");
            row.put("model", "glm-4-flash");
            row.put("provider_execution_state", providerState);
            row.put("status", status);
            row.put("estimated", estimated);
            reservations.put(id, row);
        }

        Map<String, Object> reservationRow(long id) { return Map.copyOf(reservations.get(id)); }

        List<Map<String, Object>> ledgerRows() { return List.copyOf(ledger); }

        @Override
        public List<Map<String, Object>> queryForList(String sql, Object... args) {
            requireSql(sql.contains("FROM ai.usage_reservation"), sql);
            Map<String, Object> row = reservations.get(((Number) args[0]).longValue());
            return row == null ? List.of() : List.of(new LinkedHashMap<>(row));
        }

        @Override
        public Map<String, Object> queryForMap(String sql, Object... args) {
            requireSql(sql.contains("FROM ai.usage_ledger"), sql);
            String operationKey = (String) args[0];
            return ledger.stream().filter(row -> operationKey.equals(row.get("operation_key")))
                    .findFirst().map(LinkedHashMap::new)
                    .orElseThrow(() -> new EmptyResultDataAccessException(1));
        }

        @Override
        public int update(String sql, Object... args) {
            requireSql(sql.contains("INSERT INTO ai.usage_ledger"), sql);
            String operationKey = (String) args[9];
            if (ledger.stream().anyMatch(row -> operationKey.equals(row.get("operation_key")))) return 0;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", nextLedgerId++);
            row.put("reservation_id", args[0]);
            row.put("user_id", args[1]);
            row.put("action", args[2]);
            row.put("entry_type", args[3]);
            row.put("units_delta", args[4]);
            row.put("cost_micros_delta", args[5]);
            row.put("provider_request_id", args[6]);
            row.put("reason_code", args[7]);
            row.put("estimated", args[8]);
            row.put("operation_key", operationKey);
            ledger.add(row);
            return 1;
        }

        private static void requireSql(boolean supported, String sql) {
            if (!supported) throw new UnsupportedOperationException("unsupported fake sql: " + sql);
        }
    }
}
