package com.zzp.aiagent.conversation;

import com.zzp.aiagent.model.dto.memory.ChatMessageRecord;
import java.util.*;

/** Captured per request and explicitly propagated to Reactor/worker threads. */
public final class TurnExecutionContext {
    public static final String KEY="picture-platform.turn";
    private static final ThreadLocal<TurnExecutionContext> CURRENT=new ThreadLocal<>();
    private final UUID id;
    private final String conversationKey;
    private final List<ChatMessageRecord> messages=new ArrayList<>();
    private final Map<String,Object> attributes=new java.util.concurrent.ConcurrentHashMap<>();
    public TurnExecutionContext(UUID id,String conversationKey){this.id=id;this.conversationKey=conversationKey;}
    public UUID id(){return id;}
    public String conversationKey(){return conversationKey;}
    public synchronized void stage(List<ChatMessageRecord> records){
        if(records.stream().anyMatch(r -> !conversationKey.equals(r.conversationId()))) throw new IllegalArgumentException("Foreign conversation");
        messages.addAll(records);
    }
    public synchronized List<ChatMessageRecord> messages(){return List.copyOf(messages);}
    public void put(String key,Object value){if(value==null)attributes.remove(key);else attributes.put(key,value);}
    public Object get(String key){return attributes.get(key);}
    public static TurnExecutionContext get(){return CURRENT.get();}
    public static void set(TurnExecutionContext context){if(context==null)CURRENT.remove();else CURRENT.set(context);}
    public static void clear(){CURRENT.remove();}
    public static Scope open(TurnExecutionContext context){var previous=get();set(context);return ()->set(previous);}
    public interface Scope extends AutoCloseable {void close();}
}
