package com.zzp.aiagent.repository;

import com.zzp.aiagent.model.dto.memory.ChatMessageRecord;

import java.util.List;

public interface ChatHistoryRepository {
    record ConversationSummary(String conversationId, java.time.LocalDateTime updatedAt, long messageCount) {}

    default List<ConversationSummary> listOwned(int offset, int limit) { return List.of(); }

    default void requireActive(String conversationId) {}

    void save(ChatMessageRecord record);

    /** One accepted memory write must commit as a unit. */
    void saveBatch(List<ChatMessageRecord> records);

    List<ChatMessageRecord> findByConversation(String conversationId, int limit);

    int deleteByConversation(String conversationId);

    int countByConversation(String conversationId);
}
