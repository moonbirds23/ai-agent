package com.zzp.aiagent.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.common.ThrowUtils;
import com.zzp.aiagent.exception.*;
import com.zzp.aiagent.model.vo.ChatResponseVO;
import com.zzp.aiagent.security.*;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

@Service @Profile("!test") @RequiredArgsConstructor
public class ConversationStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public record Turn(UUID id,UUID conversationId,long owner,String status,ChatResponseVO result) {
        public String key(){return ConversationKeys.owned(owner,conversationId.toString());}
        public TurnExecutionContext execution(){return new TurnExecutionContext(id,key());}
    }
    public UUID create(){
        long owner=UserExecutionContext.requireUserId();
        return jdbc.queryForObject("INSERT INTO ai.chat_conversation(user_id) VALUES(?) RETURNING id",UUID.class,owner);
    }
    public UUID resolve(String external){
        long owner=UserExecutionContext.requireUserId();
        UUID id=parseExternalId(external,"会话 ID 格式错误");
        var ids=jdbc.queryForList("SELECT id FROM ai.chat_conversation WHERE user_id=? AND (id=? OR legacy_external_id=?) AND status='ACTIVE' AND deleted_at IS NULL ORDER BY (id=?) DESC",UUID.class,owner,id,id,id);
        ThrowUtils.throwIf(ids.isEmpty(),ErrorCode.RESOURCE_NOT_FOUND);
        return ids.getFirst();
    }
    @Transactional
    public Turn begin(String external,String requestKey,String hash){
        long owner=UserExecutionContext.requireUserId();
        ThrowUtils.throwIf(requestKey==null || requestKey.isBlank() || requestKey.length()>128 || requestKey.startsWith("legacy:"),ErrorCode.PARAMS_ERROR);
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))","turn-key:"+owner+":"+requestKey);
        var old=jdbc.queryForList("SELECT * FROM ai.chat_turn WHERE user_id=? AND request_key=?",owner,requestKey);
        if(!old.isEmpty()) {
            var row=old.getFirst();UUID conversation=(UUID)row.get("conversation_id");
            lock(conversation,owner);
            ThrowUtils.throwIf(!hash.equals(row.get("request_hash")) || (external!=null && !resolve(external).equals(conversation)),
                    ErrorCode.CONFLICT_ERROR,"幂等键与原请求不一致");
            expire(conversation);
            row=jdbc.queryForMap("SELECT * FROM ai.chat_turn WHERE id=?",row.get("id"));
            if("SUCCEEDED".equals(row.get("status")))return turn(row,owner);
            ThrowUtils.throwIf("RUNNING".equals(row.get("status")),ErrorCode.CONFLICT_ERROR,"本轮已受理，请查询状态");
            Long running=jdbc.queryForObject("SELECT COUNT(*) FROM ai.chat_turn WHERE conversation_id=? AND status='RUNNING'",Long.class,conversation);
            ThrowUtils.throwIf(running!=null && running>0,ErrorCode.CONFLICT_ERROR,"会话已有正在执行的请求");
            row=jdbc.queryForMap("UPDATE ai.chat_turn SET status='RUNNING',lease_until=now()+interval '120 seconds',result=NULL,updated_at=now() WHERE id=? RETURNING *",row.get("id"));
            return turn(row,owner);
        }
        UUID conversation=external==null?create():resolve(external);
        lock(conversation,owner);expire(conversation);
        Long running=jdbc.queryForObject("SELECT COUNT(*) FROM ai.chat_turn WHERE conversation_id=? AND status='RUNNING'",Long.class,conversation);
        ThrowUtils.throwIf(running!=null && running>0,ErrorCode.CONFLICT_ERROR,"会话已有正在执行的请求");
        Long sequence=jdbc.queryForObject("UPDATE ai.chat_conversation SET next_sequence=next_sequence+1,updated_at=now() WHERE id=? RETURNING next_sequence",Long.class,conversation);
        var row=jdbc.queryForMap("INSERT INTO ai.chat_turn(conversation_id,user_id,request_key,request_hash,sequence,status,lease_until) VALUES(?,?,?,?,?,'RUNNING',now()+interval '120 seconds') RETURNING *",conversation,owner,requestKey,hash,sequence);
        return turn(row,owner);
    }
    @Transactional
    public void complete(Turn turn,TurnExecutionContext execution,ChatResponseVO result){
        long owner=UserExecutionContext.requireUserId();
        ThrowUtils.throwIf(owner!=turn.owner(),ErrorCode.RESOURCE_NOT_FOUND);
        lock(turn.conversationId(),owner);
        var live=jdbc.queryForList("SELECT id FROM ai.chat_turn WHERE id=? AND user_id=? AND status='RUNNING' AND lease_until>now() FOR UPDATE",turn.id(),owner);
        ThrowUtils.throwIf(live.isEmpty(),ErrorCode.CONFLICT_ERROR,"本轮已结束或过期");
        int ordinal=0;
        for(var message:execution.messages()) {
            jdbc.update("INSERT INTO ai.chat_message(conversation_id,user_id,turn_id,ordinal,role,content,image_refs,metadata) VALUES(?,?,?,?,?,?,?::jsonb,?::jsonb)",
                    turn.conversationId(),owner,turn.id(),ordinal++,message.role(),message.content(),encode(message.imageRefs()),encode(message.metadata()));
        }
        jdbc.update("UPDATE ai.chat_turn SET status='SUCCEEDED',result=?::jsonb,updated_at=now() WHERE id=?",encode(result),turn.id());
        jdbc.update("UPDATE ai.chat_conversation SET updated_at=now() WHERE id=?",turn.conversationId());
    }
    /** Internal finalizer uses a previously accepted turn, never accepts external actor input. */
    @Transactional
    public void stop(Turn turn,String status){
        if(!Set.of("FAILED","CANCELLED","INTERRUPTED").contains(status))throw new IllegalArgumentException();
        jdbc.queryForList("SELECT id FROM ai.chat_conversation WHERE id=? AND user_id=? FOR UPDATE",turn.conversationId(),turn.owner());
        jdbc.update("UPDATE ai.chat_turn SET status=?,updated_at=now() WHERE id=? AND user_id=? AND status='RUNNING'",status,turn.id(),turn.owner());
    }
    @Transactional
    public Map<String,Object> status(String conversation,String turnId){
        long owner=UserExecutionContext.requireUserId();UUID id=resolve(conversation);lock(id,owner);expire(id);
        var rows=jdbc.queryForList("SELECT id,conversation_id,status,result,created_at,updated_at FROM ai.chat_turn WHERE id=? AND conversation_id=? AND user_id=?",parseExternalId(turnId,"轮次 ID 格式错误"),id,owner);
        ThrowUtils.throwIf(rows.isEmpty(),ErrorCode.RESOURCE_NOT_FOUND);
        var row=new LinkedHashMap<>(rows.getFirst());
        if(row.get("result")!=null) row.put("result",decode(row.get("result").toString()));
        return row;
    }
    private void lock(UUID id,long owner){
        var rows=jdbc.queryForList("SELECT id FROM ai.chat_conversation WHERE id=? AND user_id=? AND status='ACTIVE' AND deleted_at IS NULL FOR UPDATE",id,owner);
        ThrowUtils.throwIf(rows.isEmpty(),ErrorCode.RESOURCE_NOT_FOUND);
    }
    private void expire(UUID id){jdbc.update("UPDATE ai.chat_turn SET status='INTERRUPTED',updated_at=now() WHERE conversation_id=? AND status='RUNNING' AND lease_until<=now()",id);}
    private Turn turn(Map<String,Object> row,long owner){return new Turn((UUID)row.get("id"),(UUID)row.get("conversation_id"),owner,(String)row.get("status"),row.get("result")==null?null:decode(row.get("result").toString()));}
    private UUID parseExternalId(String value,String message){
        try{return UUID.fromString(ConversationKeys.external(value));}
        catch(IllegalArgumentException | NullPointerException e){throw new BusinessException(ErrorCode.PARAMS_ERROR,message);}
    }
    private String encode(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException("Cannot serialize turn",e);}}
    private ChatResponseVO decode(String value){try{return json.readValue(value,ChatResponseVO.class);}catch(Exception e){throw new IllegalStateException("Cannot read turn",e);}}
}
