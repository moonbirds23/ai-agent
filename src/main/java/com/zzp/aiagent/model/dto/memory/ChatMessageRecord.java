package com.zzp.aiagent.model.dto.memory;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * PostgreSQL chat_message 表的 DTO。
 */
public record ChatMessageRecord(
        Long id,
        String conversationId,
        String role,
        String content,
        List<ImageRef> imageRefs,
        Map<String, Object> metadata,
        LocalDateTime createdAt,
        String turnId,
        Map<String, Object> result
) {
    public ChatMessageRecord(Long id, String conversationId, String role, String content,
                             List<ImageRef> imageRefs, Map<String, Object> metadata,
                             LocalDateTime createdAt) {
        this(id, conversationId, role, content, imageRefs, metadata, createdAt, null, null);
    }

    public ChatMessageRecord(String conversationId, String role, String content,
                             List<ImageRef> imageRefs, Map<String, Object> metadata) {
        this(null, conversationId, role, content, imageRefs, metadata, null, null, null);
    }

    public ChatMessageRecord(String conversationId, String role, String content) {
        this(null, conversationId, role, content, null, null, null, null, null);
    }

    public MessageRecord toMessageRecord() {
        return new MessageRecord(role, content, imageRefs);
    }
}
