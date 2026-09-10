package com.zzp.aiagent.usage;

import com.zzp.aiagent.common.ThrowUtils;
import com.zzp.aiagent.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Owns the hidden accepted turn that backs one paid execution issued outside a chat turn.
 *
 * <p>{@code ai.usage_reservation.turn_id} is {@code NOT NULL} with a composite foreign key to
 * {@code ai.chat_turn(id, conversation_id, user_id)}, so every reservation must belong to a real
 * turn. Standalone paid actions (semantic search, picture analysis, reindex) have no chat turn;
 * this store creates the minimal accepted turn they need, with a deterministic request key so the
 * same idempotency key can never execute twice.
 *
 * <p>The owning conversation is created {@code ARCHIVED} and soft deleted, which keeps it out of
 * conversation listing, resolution, turn listing and deletion (all of them require
 * {@code status='ACTIVE' AND deleted_at IS NULL}), so the synthetic turn is invisible to users and
 * unreachable through the conversation API.
 */
@Service
@Profile("!test")
@RequiredArgsConstructor
public class UsageStandaloneTurnStore {
    /** Reserve namespace for non-turn paid work; chat request keys must never use it. */
    public static final String REQUEST_KEY_PREFIX = "usage-standalone:";
    private static final String HIDDEN_TITLE = "AI 用量记账（内部，不可见）";
    private static final int MAX_REQUEST_KEY_LENGTH = 128;

    private final JdbcTemplate jdbc;

    public record TurnRef(UUID conversationId, UUID turnId) {}

    /** Previously accepted execution for the same idempotency key, if any. */
    public record ExecutedTurn(UUID turnId, String requestHash, String status) {}

    public Optional<ExecutedTurn> find(long userId, String requestKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id,request_hash,status FROM ai.chat_turn WHERE user_id=? AND request_key=?",
                userId, requestKey);
        if (rows.isEmpty()) return Optional.empty();
        Map<String, Object> row = rows.getFirst();
        return Optional.of(new ExecutedTurn((UUID) row.get("id"), (String) row.get("request_hash"),
                (String) row.get("status")));
    }

    /**
     * Creates the hidden conversation plus its single accepted turn in one statement, so a failure
     * can never leave a half-written pair behind. The unique key {@code (user_id, request_key)}
     * makes a repeated idempotency key fail instead of starting a second paid execution.
     */
    public TurnRef begin(long userId, String requestKey, String requestHash) {
        ThrowUtils.throwIf(requestKey == null || requestKey.isBlank()
                        || requestKey.length() > MAX_REQUEST_KEY_LENGTH
                        || !requestKey.startsWith(REQUEST_KEY_PREFIX),
                ErrorCode.PARAMS_ERROR, "独立付费动作的幂等请求键不合法");
        Map<String, Object> row = jdbc.queryForMap("""
                WITH hidden AS (
                  INSERT INTO ai.chat_conversation(user_id,title,status,deleted_at,next_sequence)
                  VALUES(?,?,'ARCHIVED',now(),1) RETURNING id
                )
                INSERT INTO ai.chat_turn(conversation_id,user_id,request_key,request_hash,sequence,status,lease_until)
                SELECT id,?,?,?,1,'RUNNING',now()+interval '120 seconds' FROM hidden
                RETURNING id,conversation_id
                """, userId, HIDDEN_TITLE, userId, requestKey, requestHash);
        return new TurnRef((UUID) row.get("conversation_id"), (UUID) row.get("id"));
    }

    /**
     * Moves the hidden turn to a terminal state so reconciliation can prove the outcome of a
     * reservation left behind by a crash instead of treating it as an open turn forever.
     */
    public void terminate(TurnRef turn, boolean succeeded) {
        jdbc.update("UPDATE ai.chat_turn SET status=?,updated_at=now() WHERE id=? AND status='RUNNING'",
                succeeded ? "SUCCEEDED" : "FAILED", turn.turnId());
    }
}
