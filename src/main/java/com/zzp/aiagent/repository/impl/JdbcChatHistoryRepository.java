package com.zzp.aiagent.repository.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.model.dto.memory.ChatMessageRecord;
import com.zzp.aiagent.model.dto.memory.ImageRef;
import com.zzp.aiagent.repository.ChatHistoryRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Repository
@Profile("legacy-history & !test")
@Slf4j
public class JdbcChatHistoryRepository implements ChatHistoryRepository {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public JdbcChatHistoryRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public void saveBatch(List<ChatMessageRecord> records) {
        if (records.isEmpty()) return;
        String conversationId=records.getFirst().conversationId();
        com.zzp.aiagent.security.UserExecutionContext.requireConversation(conversationId);
        lock(conversationId);
        requireActive(conversationId);
        for (ChatMessageRecord record : records) {
            com.zzp.aiagent.common.ThrowUtils.throwIf(!conversationId.equals(record.conversationId()),
                    com.zzp.aiagent.exception.ErrorCode.PARAMS_ERROR);
            jdbc.update("INSERT INTO chat_message (conversation_id,role,content,image_refs,metadata) VALUES (?,?,?,?::jsonb,?::jsonb)",
                    conversationId,record.role(),record.content(),toJson(record.imageRefs()),toJson(record.metadata()));
        }
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public void save(ChatMessageRecord record) {
        com.zzp.aiagent.security.UserExecutionContext.requireConversation(record.conversationId());
        lock(record.conversationId());
        requireActive(record.conversationId());
        String imageRefsJson = toJson(record.imageRefs());
        String metadataJson = toJson(record.metadata());
        jdbc.update(
                "INSERT INTO chat_message (conversation_id, role, content, image_refs, metadata) VALUES (?,?,?,?::jsonb,?::jsonb)",
                record.conversationId(), record.role(), record.content(),
                imageRefsJson, metadataJson);
    }

    @Override
    public List<ChatMessageRecord> findByConversation(String conversationId, int limit) {
        com.zzp.aiagent.security.UserExecutionContext.requireConversation(conversationId);
        requireActive(conversationId);
        String sql = """
                SELECT id, conversation_id, role, content, image_refs, metadata, created_at
                FROM (
                    SELECT * FROM chat_message
                    WHERE conversation_id = ?
                    ORDER BY created_at DESC, id DESC
                    LIMIT ?
                ) sub
                ORDER BY created_at ASC, id ASC
                """;
        return jdbc.query(sql, this::mapRow, conversationId, limit);
    }

    @Override
    @org.springframework.transaction.annotation.Transactional
    public int deleteByConversation(String conversationId) {
        com.zzp.aiagent.security.UserExecutionContext.requireConversation(conversationId);
        lock(conversationId);
        jdbc.update("INSERT INTO chat_conversation_archive(conversation_id) VALUES(?) ON CONFLICT DO NOTHING", conversationId);
        return jdbc.update("DELETE FROM chat_message WHERE conversation_id = ?", conversationId);
    }

    @Override
    public int countByConversation(String conversationId) {
        com.zzp.aiagent.security.UserExecutionContext.requireConversation(conversationId);
        requireActive(conversationId);
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_message WHERE conversation_id = ?",
                Integer.class, conversationId);
        return count != null ? count : 0;
    }

    @Override
    public void requireActive(String conversationId) {
        com.zzp.aiagent.security.UserExecutionContext.requireConversation(conversationId);
        Boolean archived=jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM chat_conversation_archive WHERE conversation_id=?)",Boolean.class,conversationId);
        com.zzp.aiagent.common.ThrowUtils.throwIf(Boolean.TRUE.equals(archived), com.zzp.aiagent.exception.ErrorCode.RESOURCE_NOT_FOUND);
    }

    private void lock(String conversationId) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",conversationId);
    }

    @Override
    public List<ConversationSummary> listOwned(int offset, int limit) {
        long owner=com.zzp.aiagent.security.UserExecutionContext.requireUserId();
        String prefix="user-"+owner+":";
        return jdbc.query("""
                SELECT m.conversation_id,MAX(m.created_at) AS updated_at,COUNT(*) AS message_count
                FROM chat_message m WHERE m.conversation_id LIKE ?
                AND NOT EXISTS(SELECT 1 FROM chat_conversation_archive a WHERE a.conversation_id=m.conversation_id)
                GROUP BY m.conversation_id ORDER BY updated_at DESC,m.conversation_id LIMIT ? OFFSET ?
                """, (rs,n) -> new ConversationSummary(rs.getString(1).substring(prefix.length()),
                        rs.getTimestamp(2).toLocalDateTime(),rs.getLong(3)), prefix+"%",limit,offset);
    }

    private ChatMessageRecord mapRow(ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new ChatMessageRecord(
                rs.getLong("id"),
                rs.getString("conversation_id"),
                rs.getString("role"),
                rs.getString("content"),
                parseImageRefs(rs.getString("image_refs")),
                parseMetadata(rs.getString("metadata")),
                toLocalDateTime(rs.getTimestamp("created_at"))
        );
    }

    private List<ImageRef> parseImageRefs(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return mapper.readValue(json, new TypeReference<List<ImageRef>>() {});
        } catch (Exception e) {
            log.warn("[ChatHistoryRepo] image_refs JSON解析失败: {}", e.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseMetadata(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return mapper.readValue(json, Map.class);
        } catch (Exception e) {
            log.warn("[ChatHistoryRepo] metadata JSON解析失败: {}", e.getMessage());
            return null;
        }
    }

    private java.time.LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts != null ? ts.toLocalDateTime() : null;
    }

    private String toJson(Object obj) {
        if (obj == null) return null;
        try {
            return mapper.writeValueAsString(obj);
        } catch (Exception e) {
            log.error("[ChatHistoryRepo] JSON序列化失败: {}", e.getMessage());
            throw new RuntimeException("JSON序列化失败", e);
        }
    }
}
