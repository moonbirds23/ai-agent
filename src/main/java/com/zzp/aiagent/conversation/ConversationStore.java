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
    public record TurnView(UUID turnId,UUID conversationId,String requestKey,long sequence,String status,
                           ChatResponseVO result,java.time.OffsetDateTime createdAt,
                           java.time.OffsetDateTime updatedAt) {}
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
    /** Read-only replay gate. It never renews, expires, or reactivates a provider execution. */
    public Optional<Turn> replay(String external, String requestKey, String hash) {
        long owner = UserExecutionContext.requireUserId();
        if (requestKey == null || requestKey.isBlank()) return Optional.empty();
        var rows = jdbc.queryForList("SELECT * FROM ai.chat_turn WHERE user_id=? AND request_key=?", owner, requestKey);
        if (rows.isEmpty()) return Optional.empty();
        var row = rows.getFirst();
        UUID conversation = (UUID) row.get("conversation_id");
        ThrowUtils.throwIf(!hash.equals(row.get("request_hash")) ||
                        (external != null && !resolve(external).equals(conversation)),
                ErrorCode.CONFLICT_ERROR, "幂等键与原请求不一致");
        if ("SUCCEEDED".equals(row.get("status"))) return Optional.of(turn(row, owner));
        if ("RUNNING".equals(row.get("status"))) {
            throw new com.zzp.aiagent.usage.UsageLimitException(ErrorCode.CONFLICT_ERROR,
                    "TURN_RUNNING", true, null, true, "本轮已受理，请查询原 turn 状态");
        }
        throw new com.zzp.aiagent.usage.UsageLimitException(ErrorCode.CONFLICT_ERROR,
                "TURN_TERMINAL", false, null, true, "本轮已终止；重新执行必须使用新的幂等键");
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
            // A request key identifies one provider execution forever. Terminal
            // turns are observable history, never a retry handle.
            throw new BusinessException(ErrorCode.CONFLICT_ERROR,"本轮已终止；重新执行必须使用新的幂等键");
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
        jdbc.update("UPDATE ai.chat_turn SET status='SUCCEEDED',result=?::jsonb,updated_at=now() WHERE id=?",encode(stable(result)),turn.id());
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
    public TurnView status(String conversation,String turnId){
        long owner=UserExecutionContext.requireUserId();UUID id=resolve(conversation);lock(id,owner);expire(id);
        var rows=jdbc.queryForList("SELECT id,conversation_id,request_key,sequence,status,result,created_at,updated_at FROM ai.chat_turn WHERE id=? AND conversation_id=? AND user_id=?",parseExternalId(turnId,"轮次 ID 格式错误"),id,owner);
        ThrowUtils.throwIf(rows.isEmpty(),ErrorCode.RESOURCE_NOT_FOUND);
        return view(rows.getFirst());
    }
    @Transactional
    public List<TurnView> list(String conversation,int offset,int limit){
        long owner=UserExecutionContext.requireUserId();UUID id=resolve(conversation);lock(id,owner);expire(id);
        return jdbc.queryForList("SELECT id,conversation_id,request_key,sequence,status,result,created_at,updated_at FROM ai.chat_turn WHERE conversation_id=? AND user_id=? ORDER BY sequence DESC LIMIT ? OFFSET ?",id,owner,limit,offset)
                .stream().map(this::view).toList();
    }
    @Transactional
    public TurnView cancel(String conversation,String turnId){
        long owner=UserExecutionContext.requireUserId();UUID conversationId=resolve(conversation);lock(conversationId,owner);expire(conversationId);
        UUID id=parseExternalId(turnId,"轮次 ID 格式错误");
        var rows=jdbc.queryForList("SELECT id FROM ai.chat_turn WHERE id=? AND conversation_id=? AND user_id=? FOR UPDATE",id,conversationId,owner);
        ThrowUtils.throwIf(rows.isEmpty(),ErrorCode.RESOURCE_NOT_FOUND);
        Long accepted=jdbc.queryForObject("SELECT count(*) FROM ai.usage_reservation WHERE turn_id=? AND provider_execution_state IN ('ACCEPTED','SUCCEEDED','UNKNOWN')",Long.class,id);
        // The endpoint cancels only local waiting. An accepted paid execution remains RUNNING/observable
        // until its background finalizer records the provider outcome and charge.
        if(accepted!=null && accepted>0)return status(conversation,turnId);
        jdbc.update("UPDATE ai.chat_turn SET status='CANCELLED',updated_at=now() WHERE id=? AND status='RUNNING'",id);
        return status(conversation,turnId);
    }
    /**
     * G3.4 归档契约：一个事务内取消未完成 turn 并把会话标记为 ARCHIVED。
     *
     * <p>归档后 {@link #resolve resolve}/{@code requireActive}/{@code listOwned} 全部只认
     * {@code status='ACTIVE'}，因此会话列表不可见、历史不可恢复访问，也不能再开启新 turn。
     * 先取消 RUNNING turn 再改状态，避免在途 turn 的 finalizer 把会话写回可见。
     *
     * <p>历史消息行保留（软删除语义）；deleted_at 由 {@code ChatHistoryRepository} 的软删除
     * 路径补齐，任一路径单独检查 status 也足够拒绝访问。
     *
     * @return true 表示本次调用完成了归档
     */
    @Transactional
    public boolean archive(String conversationKey){
        long owner=UserExecutionContext.requireUserId();
        UUID id=conversationId(conversationKey,owner);
        var rows=jdbc.queryForList("SELECT id FROM ai.chat_conversation WHERE id=? AND user_id=? AND status='ACTIVE' AND deleted_at IS NULL FOR UPDATE",UUID.class,id,owner);
        ThrowUtils.throwIf(rows.isEmpty(),ErrorCode.RESOURCE_NOT_FOUND);
        jdbc.update("UPDATE ai.chat_turn SET status='CANCELLED',updated_at=now() WHERE conversation_id=? AND user_id=? AND status='RUNNING'",id,owner);
        jdbc.update("UPDATE ai.chat_conversation SET status='ARCHIVED',updated_at=now() WHERE id=? AND user_id=?",id,owner);
        return true;
    }
    /** Owner 校验在 {@link UserExecutionContext#requireConversation} 内完成，跨用户直接 401。 */
    private UUID conversationId(String key,long owner){
        UserExecutionContext.requireConversation(key);
        if(key==null || !key.startsWith("user-"+owner+":")) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        return parseExternalId(key.substring(key.indexOf(':')+1),"会话 ID 格式错误");
    }
    private void lock(UUID id,long owner){
        var rows=jdbc.queryForList("SELECT id FROM ai.chat_conversation WHERE id=? AND user_id=? AND status='ACTIVE' AND deleted_at IS NULL FOR UPDATE",id,owner);
        ThrowUtils.throwIf(rows.isEmpty(),ErrorCode.RESOURCE_NOT_FOUND);
    }
    private void expire(UUID id){jdbc.update("UPDATE ai.chat_turn SET status='INTERRUPTED',updated_at=now() WHERE conversation_id=? AND status='RUNNING' AND lease_until<=now()",id);}
    private Turn turn(Map<String,Object> row,long owner){return new Turn((UUID)row.get("id"),(UUID)row.get("conversation_id"),owner,(String)row.get("status"),row.get("result")==null?null:decode(row.get("result").toString()));}
    private TurnView view(Map<String,Object> row){
        return new TurnView((UUID)row.get("id"),(UUID)row.get("conversation_id"),(String)row.get("request_key"),
                ((Number)row.get("sequence")).longValue(),(String)row.get("status"),
                row.get("result")==null?null:decode(row.get("result").toString()),
                ((java.sql.Timestamp)row.get("created_at")).toInstant().atOffset(java.time.ZoneOffset.UTC),
                ((java.sql.Timestamp)row.get("updated_at")).toInstant().atOffset(java.time.ZoneOffset.UTC));
    }
    private ChatResponseVO stable(ChatResponseVO value){
        if(value==null || value.pictureId()==null)return value;
        return new ChatResponseVO(value.chatId(),value.type(),value.message(),null,null,value.turnId(),value.pictureId(),value.savedToGallery());
    }
    private UUID parseExternalId(String value,String message){
        try{return UUID.fromString(ConversationKeys.external(value));}
        catch(IllegalArgumentException | NullPointerException e){throw new BusinessException(ErrorCode.PARAMS_ERROR,message);}
    }
    private String encode(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException("Cannot serialize turn",e);}}
    private ChatResponseVO decode(String value){try{return json.readValue(value,ChatResponseVO.class);}catch(Exception e){throw new IllegalStateException("Cannot read turn",e);}}
}
