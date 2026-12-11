package com.zzp.aiagent.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.security.LoginFailure;
import com.zzp.aiagent.security.UserExecutionContext;
import com.zzp.aiagent.security.VerifiedIdentity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * G3.4：会话归档（ARCHIVED 软删除 + 取消未完成 turn）与 owner 隔离。
 *
 * <p>用假 JdbcTemplate 取代真实数据库，断言的是归档状态机本身写下的语句与绑定参数：
 * owner 始终参与匹配、RUNNING turn 先取消、会话再转 ARCHIVED。
 */
class ConversationArchiveTest {

    private static final long OWNER = 7001L;

    private FakeJdbc jdbc;
    private ConversationStore store;
    private AiChatHistoryRepository history;

    @BeforeEach
    void setUp() {
        jdbc = new FakeJdbc();
        var mapper = new ObjectMapper().findAndRegisterModules();
        store = new ConversationStore(jdbc, mapper);
        history = new AiChatHistoryRepository(jdbc, mapper);
        UserExecutionContext.set(new VerifiedIdentity(OWNER, "test-token", () -> {}));
    }

    @AfterEach
    void tearDown() {
        UserExecutionContext.clear();
    }

    @Test
    void archiveCancelsRunningTurnsThenMarksConversationArchived() {
        UUID conversationId = UUID.randomUUID();
        jdbc.selectResult = List.of(row(conversationId));

        assertThat(store.archive(key(conversationId))).isTrue();

        assertThat(jdbc.statements).hasSize(3);
        assertThat(jdbc.statements.get(0))
                .contains("FOR UPDATE").contains("user_id=?").contains("status='ACTIVE'").contains("deleted_at IS NULL");
        assertThat(jdbc.arguments.get(0)).containsExactly(conversationId, OWNER);
        assertThat(jdbc.statements.get(1))
                .contains("UPDATE ai.chat_turn").contains("status='CANCELLED'").contains("status='RUNNING'");
        assertThat(jdbc.arguments.get(1)).containsExactly(conversationId, OWNER);
        assertThat(jdbc.statements.get(2))
                .contains("UPDATE ai.chat_conversation").contains("status='ARCHIVED'");
        assertThat(jdbc.arguments.get(2)).containsExactly(conversationId, OWNER);
    }

    @Test
    void archivingAnotherUsersConversationIsRejectedBeforeAnyQuery() {
        UUID conversationId = UUID.randomUUID();
        jdbc.selectResult = List.of(row(conversationId));

        try (var other = UserExecutionContext.open(new VerifiedIdentity(OWNER + 1, "other-token", () -> {}))) {
            assertThatThrownBy(() -> store.archive(key(conversationId)))
                    .isInstanceOf(LoginFailure.class);
        }

        assertThat(jdbc.statements).isEmpty();
    }

    @Test
    void archivedOrForeignConversationCannotBeResolvedListedOrRead() {
        UUID conversationId = UUID.randomUUID();
        jdbc.selectResult = List.of();

        assertThatThrownBy(() -> store.resolve(conversationId.toString()))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> store.list(conversationId.toString(), 0, 20))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> history.findByConversation(key(conversationId), 100))
                .isInstanceOf(BusinessException.class);

        assertThat(jdbc.statements).allSatisfy(sql ->
                assertThat(sql).contains("user_id=?").contains("status='ACTIVE'").contains("deleted_at IS NULL"));
        assertThat(jdbc.arguments.get(0)).containsExactly(OWNER, conversationId, conversationId, conversationId);
    }

    @Test
    void archivedConversationDisappearsFromOwnedConversationList() {
        jdbc.selectResult = List.of();

        assertThat(history.listOwned(0, 20)).isEmpty();

        assertThat(jdbc.statements).hasSize(1);
        assertThat(jdbc.statements.getFirst())
                .contains("c.user_id=?").contains("status='ACTIVE'").contains("deleted_at IS NULL");
        assertThat(jdbc.arguments.getFirst()).containsExactly(OWNER, 20, 0);
    }

    private static String key(UUID conversationId) {
        return "user-" + OWNER + ":" + conversationId;
    }

    private static Map<String, Object> row(UUID id) {
        Map<String, Object> row = new HashMap<>();
        row.put("id", id);
        return row;
    }

    /** 只记录语句与参数；不连数据库。 */
    private static final class FakeJdbc extends JdbcTemplate {
        private final List<String> statements = new ArrayList<>();
        private final List<List<Object>> arguments = new ArrayList<>();
        private List<Map<String, Object>> selectResult = List.of();

        @Override
        public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
            record(sql, args);
            return cast(selectResult);
        }

        @Override
        public List<Map<String, Object>> queryForList(String sql, Object... args) {
            record(sql, args);
            return selectResult;
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            record(sql, args);
            return cast(selectResult);
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            record(sql, args);
            return null;
        }

        @Override
        public int update(String sql, Object... args) {
            record(sql, args);
            return 1;
        }

        @SuppressWarnings("unchecked")
        private static <T> List<T> cast(List<?> values) {
            return (List<T>) values;
        }

        private void record(String sql, Object... args) {
            statements.add(sql);
            arguments.add(Arrays.asList(args));
        }
    }
}
