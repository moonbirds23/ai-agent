package com.zzp.aiagent.conversation;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.common.ThrowUtils;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.memory.*;
import com.zzp.aiagent.repository.ChatHistoryRepository;
import com.zzp.aiagent.security.*;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

@Repository @Profile("!test") @Primary @RequiredArgsConstructor
public class AiChatHistoryRepository implements ChatHistoryRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private UUID id(String key){UserExecutionContext.requireConversation(key);return UUID.fromString(key.substring(key.indexOf(':')+1));}
    @Override public void save(ChatMessageRecord record){saveBatch(List.of(record));}
    @Override public void saveBatch(List<ChatMessageRecord> records){
        if(records.isEmpty())return;
        String key=records.getFirst().conversationId();requireActive(key);
        var turn=TurnExecutionContext.get();
        ThrowUtils.throwIf(turn==null || !key.equals(turn.conversationKey()),ErrorCode.CONFLICT_ERROR,"消息必须属于已接受的 turn");
        turn.stage(records);
    }
    @Override public void requireActive(String key){
        UUID id=id(key);long owner=UserExecutionContext.requireUserId();
        Boolean active=jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM ai.chat_conversation WHERE id=? AND user_id=? AND status='ACTIVE' AND deleted_at IS NULL)",Boolean.class,id,owner);
        ThrowUtils.throwIf(!Boolean.TRUE.equals(active),ErrorCode.RESOURCE_NOT_FOUND);
    }
    @Override public List<ChatMessageRecord> findByConversation(String key,int limit){
        requireActive(key);long owner=UserExecutionContext.requireUserId();
        return jdbc.query("SELECT * FROM (SELECT m.*,t.sequence,t.result AS turn_result FROM ai.chat_message m JOIN ai.chat_turn t ON t.id=m.turn_id WHERE m.conversation_id=? AND m.user_id=? AND t.status='SUCCEEDED' ORDER BY t.sequence DESC,m.ordinal DESC LIMIT ?) h ORDER BY sequence,ordinal",
                (rs,n)->new ChatMessageRecord(rs.getLong("id"),key,rs.getString("role"),rs.getString("content"),
                        decode(rs.getString("image_refs"),new TypeReference<List<ImageRef>>(){}),
                        decode(rs.getString("metadata"),new TypeReference<Map<String,Object>>(){}),
                        rs.getTimestamp("created_at").toLocalDateTime(),rs.getString("turn_id"),
                        decode(rs.getString("turn_result"),new TypeReference<Map<String,Object>>(){})),
                id(key),owner,Math.max(0,Math.min(limit,1000)));
    }
    @Override @Transactional public int deleteByConversation(String key){
        UUID id=id(key);long owner=UserExecutionContext.requireUserId();
        var rows=jdbc.queryForList("SELECT id FROM ai.chat_conversation WHERE id=? AND user_id=? AND deleted_at IS NULL FOR UPDATE",id,owner);
        ThrowUtils.throwIf(rows.isEmpty(),ErrorCode.RESOURCE_NOT_FOUND);
        jdbc.update("UPDATE ai.chat_turn SET status='CANCELLED',updated_at=now() WHERE conversation_id=? AND status='RUNNING'",id);
        return jdbc.update("UPDATE ai.chat_conversation SET status='ARCHIVED',deleted_at=now(),updated_at=now() WHERE id=?",id);
    }
    @Override public int countByConversation(String key){requireActive(key);return jdbc.queryForObject("SELECT COUNT(*) FROM ai.chat_message WHERE conversation_id=? AND user_id=?",Integer.class,id(key),UserExecutionContext.requireUserId());}
    @Override public List<ConversationSummary> listOwned(int offset,int limit){
        return jdbc.query("SELECT c.id,c.updated_at,(SELECT COUNT(*) FROM ai.chat_message m WHERE m.conversation_id=c.id AND m.user_id=c.user_id) AS messages FROM ai.chat_conversation c WHERE c.user_id=? AND c.status='ACTIVE' AND c.deleted_at IS NULL ORDER BY c.updated_at DESC,c.id LIMIT ? OFFSET ?",
                (rs,n)->new ConversationSummary(rs.getString(1),rs.getTimestamp(2).toLocalDateTime(),rs.getLong(3)),UserExecutionContext.requireUserId(),limit,offset);
    }
    private <T>T decode(String value,TypeReference<T> type){if(value==null)return null;try{return json.readValue(value,type);}catch(Exception e){throw new IllegalStateException("Invalid persisted message",e);}}
}
