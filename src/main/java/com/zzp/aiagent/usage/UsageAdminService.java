package com.zzp.aiagent.usage;

import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

@Service
@Profile("!test")
@RequiredArgsConstructor
public class UsageAdminService {
    private final JdbcTemplate jdbc;
    private final UsageReservationService reservations;

    public record UsageItem(String action, long callCount, long successCount, long failureCount,
                            long rejectedCount, long generatedPictureCount, long unsettledCount,
                            long costMicros, boolean estimated) {}
    public record UsagePage(List<UsageItem> items, int page, int pageSize, long total) {}

    /** Result of a manual reconciliation adjustment: the appended ledger row plus the reservation summary. */
    public record Adjustment(long reservationId, long userId, String action, String status,
                             String providerExecutionState, boolean reservationEstimated,
                             long unitsDelta, long costMicrosDelta, String reasonCode, String operationKey,
                             long ledgerEntryId, boolean applied) {}

    /** Appends an admin ADJUST correction and reports the reservation it belongs to. */
    public Adjustment adjust(long reservationId, Long unitsDelta, Long costMicrosDelta, String reason,
                             String idempotencyKey) {
        var entry = reservations.adminAdjust(reservationId, unitsDelta, costMicrosDelta, reason, idempotencyKey);
        var reservation = reservations.findById(reservationId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "用量预占记录不存在"));
        return new Adjustment(reservation.id(), reservation.userId(), reservation.action().name(),
                reservation.status(), reservation.providerExecutionState(), reservation.estimated(),
                entry.unitsDelta(), entry.costMicrosDelta(), entry.reasonCode(), entry.operationKey(),
                entry.id(), entry.applied());
    }

    public UsagePage query(Instant from, Instant to, UsageAction action, int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(100, Math.max(1, pageSize));
        String actionFilter = action == null ? "" : " AND r.action=?";
        java.sql.Timestamp fromValue=java.sql.Timestamp.from(from),toValue=java.sql.Timestamp.from(to);
        Object[] countArgs = action == null ? new Object[]{fromValue, toValue} : new Object[]{fromValue, toValue, action.name()};
        Long total = jdbc.queryForObject("SELECT count(DISTINCT r.action) FROM ai.usage_reservation r WHERE r.created_at>=? AND r.created_at<?" + actionFilter,
                Long.class, countArgs);
        String sql = """
                WITH ledger AS (
                  SELECT reservation_id,sum(cost_micros_delta) cost_micros
                  FROM ai.usage_ledger GROUP BY reservation_id
                )
                SELECT r.action,
                  count(*) call_count,
                  count(*) FILTER (WHERE r.status='SETTLED') success_count,
                  count(*) FILTER (WHERE r.provider_execution_state IN ('FAILED','UNKNOWN')) failure_count,
                  count(*) FILTER (WHERE r.status='RELEASED') rejected_count,
                  count(*) FILTER (WHERE r.status='SETTLED' AND r.action IN ('TEXT_TO_IMAGE','REFERENCE_TO_IMAGE')) generated_count,
                  count(*) FILTER (WHERE r.status IN ('RESERVED','EXPIRED_REVIEW')) unsettled_count,
                  COALESCE(sum(l.cost_micros),0) cost_micros,
                  bool_or(r.estimated) estimated
                FROM ai.usage_reservation r LEFT JOIN ledger l ON l.reservation_id=r.id
                WHERE r.created_at>=? AND r.created_at<?
                """ + actionFilter + " GROUP BY r.action ORDER BY r.action LIMIT ? OFFSET ?";
        java.util.ArrayList<Object> args = new java.util.ArrayList<>(java.util.List.of(fromValue, toValue));
        if (action != null) args.add(action.name());
        args.add(safeSize); args.add((safePage - 1) * safeSize);
        List<UsageItem> items = jdbc.query(sql, (rs, n) -> new UsageItem(rs.getString("action"),
                rs.getLong("call_count"), rs.getLong("success_count"), rs.getLong("failure_count"),
                rs.getLong("rejected_count"), rs.getLong("generated_count"), rs.getLong("unsettled_count"),
                rs.getLong("cost_micros"), rs.getBoolean("estimated")), args.toArray());
        return new UsagePage(items, safePage, safeSize, total == null ? 0 : total);
    }
}
