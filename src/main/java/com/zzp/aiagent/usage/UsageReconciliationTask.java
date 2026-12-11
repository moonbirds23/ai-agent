package com.zzp.aiagent.usage;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Repairs only states that PostgreSQL can prove. UNKNOWN is deliberately left for review. */
@Component
@Profile("!test")
@RequiredArgsConstructor
@Slf4j
public class UsageReconciliationTask {
    private final JdbcTemplate jdbc;

    @Scheduled(fixedDelayString = "${app.usage.reconciliation-delay:5m}")
    @Transactional
    public void reconcile() {
        int succeeded = jdbc.update("""
                WITH changed AS (
                  UPDATE ai.usage_reservation r SET provider_execution_state='SUCCEEDED',status='SETTLED',updated_at=now()
                  FROM ai.chat_turn t WHERE r.turn_id=t.id AND t.status='SUCCEEDED'
                    AND r.status='RESERVED' AND r.provider_execution_state IN ('ACCEPTED','SUCCEEDED')
                  RETURNING r.*
                )
                INSERT INTO ai.usage_ledger(reservation_id,user_id,action,entry_type,units_delta,cost_micros_delta,
                  reason_code,estimated,operation_key)
                SELECT id,user_id,action,'SETTLE',0,0,'RECONCILE_PROVEN_SUCCESS',estimated,'settle:'||id FROM changed
                ON CONFLICT(operation_key) DO NOTHING
                """);
        int unknown = jdbc.update("""
                UPDATE ai.usage_reservation SET provider_execution_state='UNKNOWN',status='EXPIRED_REVIEW',updated_at=now()
                WHERE status='RESERVED' AND provider_execution_state IN ('ACCEPTED','UNKNOWN') AND expires_at<=now()
                """);
        int released = jdbc.update("""
                WITH candidates AS (
                  SELECT r.* FROM ai.usage_reservation r JOIN ai.chat_turn t ON t.id=r.turn_id
                  WHERE r.status='RESERVED' AND r.provider_execution_state='NOT_SENT'
                    AND t.status IN ('FAILED','CANCELLED','INTERRUPTED') FOR UPDATE OF r
                ), changed AS (
                  UPDATE ai.usage_reservation r SET status='RELEASED',updated_at=now()
                  FROM candidates c WHERE r.id=c.id RETURNING r.*
                )
                INSERT INTO ai.usage_ledger(reservation_id,user_id,action,entry_type,units_delta,cost_micros_delta,
                  reason_code,estimated,operation_key)
                SELECT id,user_id,action,'RELEASE',-reserved_units,-reserved_cost_micros,
                  'RECONCILE_NOT_SENT_TERMINAL',true,'release:'||id FROM changed
                ON CONFLICT(operation_key) DO NOTHING
                """);
        if (succeeded + unknown + released > 0) {
            log.info("[UsageReconciliation] succeededState={} unknown={} released={}", succeeded, unknown, released);
        }
    }
}
