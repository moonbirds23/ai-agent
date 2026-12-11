package com.zzp.aiagent.usage;

import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.security.UserExecutionContext;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
@Profile("!test")
@RequiredArgsConstructor
public class UsageReservationService {
    /** ai.usage_ledger.reason_code is varchar(64); keeping the guard here avoids a raw DB error. */
    public static final int MAX_REASON_LENGTH = 64;
    public static final String ADMIN_ADJUST_OPERATION_KEY_PREFIX = "admin-adjust:";
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 100;

    private final JdbcTemplate jdbc;
    private final UsageProperties properties;

    @Transactional
    public UsageReservation reserve(UUID conversationId, UUID turnId, String requestKey, UsageAction action) {
        long userId = UserExecutionContext.requireUserId();
        UsageProperties.Policy policy = properties.policy(action);
        Instant resetAt = Instant.now().atZone(ZoneOffset.UTC).toLocalDate().plusDays(1)
                .atStartOfDay(ZoneOffset.UTC).toInstant();
        if (!properties.isEnabled() || (properties.isAllowlistOnly() && !properties.getAllowedUserIds().contains(userId))
                || policy.getDailyQuota() <= 0) {
            throw new UsageLimitException(ErrorCode.QUOTA_EXCEEDED, "DAILY_" + action, false, resetAt, false,
                    "该 AI 能力尚未开放或当日额度为零");
        }
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",
                "usage:" + userId + ":" + action + ":" + Instant.now().atZone(ZoneOffset.UTC).toLocalDate());
        var existing = jdbc.queryForList("SELECT * FROM ai.usage_reservation WHERE user_id=? AND request_key=? AND action=?",
                userId, requestKey, action.name());
        if (!existing.isEmpty()) return map(existing.getFirst());

        Long consumed = jdbc.queryForObject("""
                SELECT COALESCE(sum(l.units_delta),0) FROM ai.usage_ledger l
                WHERE l.user_id=? AND l.action=? AND l.created_at>=date_trunc('day',now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC'
                """, Long.class, userId, action.name());
        long requested = Math.max(0, policy.getReservedUnits());
        if (consumed == null || consumed > policy.getDailyQuota() - requested) {
            throw new UsageLimitException(ErrorCode.QUOTA_EXCEEDED, "DAILY_" + action, false, resetAt, false,
                    "当日 AI 额度已用尽");
        }
        long budget = properties.getDailyPlatformBudgetMicros();
        if (budget <= 0) {
            throw new UsageLimitException(ErrorCode.QUOTA_EXCEEDED, "PLATFORM_BUDGET", false, resetAt, false,
                    "平台 AI 预算未配置或已关闭");
        }
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", "usage:platform-budget:" + resetAt);
        Long platformCost = jdbc.queryForObject("""
                SELECT COALESCE(sum(cost_micros_delta),0) FROM ai.usage_ledger
                WHERE created_at>=date_trunc('day',now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC'
                """, Long.class);
        long reserveCost = Math.max(0, policy.getReservedCostMicros());
        if (platformCost == null || platformCost > budget - reserveCost) {
            throw new UsageLimitException(ErrorCode.QUOTA_EXCEEDED, "PLATFORM_BUDGET", false, resetAt, false,
                    "平台当日 AI 预算已用尽");
        }
        try {
            Map<String,Object> row = jdbc.queryForMap("""
                    INSERT INTO ai.usage_reservation(user_id,conversation_id,turn_id,request_key,action,reserved_units,
                      reserved_cost_micros,provider,model,expires_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?) RETURNING *
                    """, userId, conversationId, turnId, requestKey, action.name(), requested, reserveCost,
                    policy.getProvider(), policy.getModel(), java.sql.Timestamp.from(Instant.now().plus(properties.getReservationTtl())));
            UsageReservation reservation = map(row);
            append(reservation, "RESERVE", requested, reserveCost, null, "INITIAL_RESERVATION", true,
                    "reserve:" + reservation.id());
            return reservation;
        } catch (DuplicateKeyException raced) {
            return map(jdbc.queryForMap("SELECT * FROM ai.usage_reservation WHERE user_id=? AND request_key=? AND action=?",
                    userId, requestKey, action.name()));
        }
    }

    @Transactional
    public UsageReservation reserveForTurn(UUID turnId, UsageAction action) {
        long userId=UserExecutionContext.requireUserId();
        Map<String,Object> turn=jdbc.queryForMap(
                "SELECT conversation_id,request_key FROM ai.chat_turn WHERE id=? AND user_id=?",turnId,userId);
        return reserve((UUID)turn.get("conversation_id"),turnId,(String)turn.get("request_key"),action);
    }

    public Optional<UsageReservation> findByTurnAction(UUID turnId, UsageAction action) {
        long userId=UserExecutionContext.requireUserId();
        var rows=jdbc.queryForList("SELECT * FROM ai.usage_reservation WHERE turn_id=? AND user_id=? AND action=?",
                turnId,userId,action.name());
        return rows.isEmpty()?Optional.empty():Optional.of(map(rows.getFirst()));
    }

    @Transactional
    public void markAccepted(UsageReservation reservation) { transitionProvider(reservation, "NOT_SENT", "ACCEPTED"); }
    @Transactional
    public void markSucceeded(UsageReservation reservation) { transitionProvider(reservation, "ACCEPTED", "SUCCEEDED"); }
    @Transactional
    public void markFailed(UsageReservation reservation) {
        jdbc.update("UPDATE ai.usage_reservation SET provider_execution_state='FAILED',updated_at=now() WHERE id=? AND provider_execution_state IN ('NOT_SENT','ACCEPTED')", reservation.id());
    }
    @Transactional
    public void markUnknown(UsageReservation reservation, String reason) {
        int changed=jdbc.update("UPDATE ai.usage_reservation SET provider_execution_state='UNKNOWN',status='EXPIRED_REVIEW',updated_at=now() WHERE id=? AND status='RESERVED'", reservation.id());
        if(changed==1) append(reservation, "ADJUST", 0, 0, null, reason, true, "review:" + reservation.id());
    }

    @Transactional
    public UsageReservation settle(UsageReservation reservation, Long actualUnits, Long actualCostMicros,
                                   String providerRequestId, boolean estimated) {
        lock(reservation.id());
        UsageReservation current = get(reservation.id());
        if ("SETTLED".equals(current.status())) return current;
        if (!"RESERVED".equals(current.status())) return current;
        long units = actualUnits == null ? current.reservedUnits() : Math.max(0, actualUnits);
        long cost = actualCostMicros == null ? current.reservedCostMicros() : Math.max(0, actualCostMicros);
        int changed = jdbc.update("UPDATE ai.usage_reservation SET status='SETTLED',estimated=?,updated_at=now() WHERE id=? AND status='RESERVED'",
                estimated, current.id());
        if (changed == 1) append(current, "SETTLE", units-current.reservedUnits(), cost-current.reservedCostMicros(),
                providerRequestId, "PROVIDER_COMPLETED", estimated, "settle:" + current.id());
        return get(current.id());
    }

    @Transactional
    public UsageReservation release(UsageReservation reservation, String reason) {
        lock(reservation.id());
        UsageReservation current = get(reservation.id());
        if ("RELEASED".equals(current.status()) || "SETTLED".equals(current.status()) || "EXPIRED_REVIEW".equals(current.status())) return current;
        int changed = jdbc.update("UPDATE ai.usage_reservation SET status='RELEASED',updated_at=now() WHERE id=? AND status='RESERVED' AND provider_execution_state IN ('NOT_SENT','FAILED')", current.id());
        if (changed == 1) append(current, "RELEASE", -current.reservedUnits(), -current.reservedCostMicros(), null,
                reason, true, "release:" + current.id());
        return get(current.id());
    }

    /**
     * Admin driven correction of already incurred usage. Appends an ADJUST ledger entry and deliberately
     * leaves the reservation state machine untouched: the ledger is the immutable source of truth for
     * quota/budget consumption, the reservation only records the original pre-authorisation decision.
     * @param idempotencyKey optional caller supplied retry key; repeating it appends nothing.
     */
    @Transactional
    public LedgerEntry adminAdjust(long reservationId, Long unitsDelta, Long costMicrosDelta, String reason,
                                   String idempotencyKey) {
        long units = unitsDelta == null ? 0L : unitsDelta;
        long cost = costMicrosDelta == null ? 0L : costMicrosDelta;
        if (units == 0 && cost == 0)
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "调整量不能同时为零");
        String reasonCode = reason == null ? "" : reason.strip();
        if (reasonCode.isEmpty()) throw new BusinessException(ErrorCode.PARAMS_ERROR, "调整原因不能为空");
        if (reasonCode.length() > MAX_REASON_LENGTH)
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "调整原因不能超过 " + MAX_REASON_LENGTH + " 个字符");
        lock(reservationId);
        UsageReservation current = findById(reservationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "用量预占记录不存在"));
        String operationKey = operationKey(reservationId, idempotencyKey);
        boolean applied = append(current, "ADJUST", units, cost, null, reasonCode, true, operationKey) == 1;
        return ledgerEntry(operationKey, applied);
    }

    /** Admin scoped read for reconciliation: deliberately not filtered by the caller's user id. */
    public Optional<UsageReservation> findById(long reservationId) {
        var rows = jdbc.queryForList("SELECT * FROM ai.usage_reservation WHERE id=?", reservationId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(map(rows.getFirst()));
    }

    private static String operationKey(long reservationId, String idempotencyKey) {
        String suffix = idempotencyKey == null ? "" : idempotencyKey.strip();
        if (suffix.isEmpty()) suffix = UUID.randomUUID().toString();
        if (suffix.length() > MAX_IDEMPOTENCY_KEY_LENGTH)
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "幂等键过长");
        return ADMIN_ADJUST_OPERATION_KEY_PREFIX + reservationId + ":" + suffix;
    }

    private LedgerEntry ledgerEntry(String operationKey, boolean applied) {
        Map<String,Object> row = jdbc.queryForMap("SELECT * FROM ai.usage_ledger WHERE operation_key=?", operationKey);
        return new LedgerEntry(((Number)row.get("id")).longValue(), ((Number)row.get("reservation_id")).longValue(),
                (String)row.get("entry_type"), ((Number)row.get("units_delta")).longValue(),
                ((Number)row.get("cost_micros_delta")).longValue(), (String)row.get("reason_code"),
                Boolean.TRUE.equals(row.get("estimated")), (String)row.get("operation_key"), applied);
    }

    private void transitionProvider(UsageReservation reservation, String from, String to) {
        jdbc.update("UPDATE ai.usage_reservation SET provider_execution_state=?,updated_at=now() WHERE id=? AND provider_execution_state=? AND status='RESERVED'", to, reservation.id(), from);
    }
    private void lock(long id) { jdbc.queryForList("SELECT id FROM ai.usage_reservation WHERE id=? FOR UPDATE", id); }
    private UsageReservation get(long id) { return map(jdbc.queryForMap("SELECT * FROM ai.usage_reservation WHERE id=?", id)); }
    /** Appends one immutable ledger row; returns 0 when the operation key was already used. */
    private int append(UsageReservation r, String type, long units, long cost, String requestId, String reason,
                       boolean estimated, String operationKey) {
        return jdbc.update("""
                INSERT INTO ai.usage_ledger(reservation_id,user_id,action,entry_type,units_delta,cost_micros_delta,
                  provider_request_id,reason_code,estimated,operation_key) VALUES(?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(operation_key) DO NOTHING
                """, r.id(), r.userId(), r.action().name(), type, units, cost, requestId, reason, estimated, operationKey);
    }
    /** One immutable ai.usage_ledger row. {@code applied} is false when this call only replayed an existing key. */
    public record LedgerEntry(long id, long reservationId, String entryType, long unitsDelta, long costMicrosDelta,
                              String reasonCode, boolean estimated, String operationKey, boolean applied) {}

    private UsageReservation map(Map<String,Object> row) {
        return new UsageReservation(((Number)row.get("id")).longValue(), ((Number)row.get("user_id")).longValue(),
                (UUID)row.get("conversation_id"), (UUID)row.get("turn_id"), (String)row.get("request_key"),
                UsageAction.valueOf((String)row.get("action")), ((Number)row.get("reserved_units")).longValue(),
                ((Number)row.get("reserved_cost_micros")).longValue(), (String)row.get("provider"),
                (String)row.get("model"), (String)row.get("provider_execution_state"), (String)row.get("status"),
                Boolean.TRUE.equals(row.get("estimated")));
    }
}
