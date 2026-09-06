package com.zzp.aiagent.security;

/** Captured authenticated identity, explicitly installed for request/task/reactor execution. */
public final class UserExecutionContext {
    public static final String KEY="picture-platform.identity";
    private static final ThreadLocal<VerifiedIdentity> CURRENT=new ThreadLocal<>();
    private UserExecutionContext() {}
    public static VerifiedIdentity get() { return CURRENT.get(); }
    public static void set(VerifiedIdentity value) { if(value==null) CURRENT.remove(); else CURRENT.set(value); }
    public static void clear() { CURRENT.remove(); }
    public static long requireUserId() {
        VerifiedIdentity identity=CURRENT.get();
        if(identity==null) throw new LoginFailure(401);
        identity.revalidate();
        return identity.userId();
    }
    public static long requireFreshUserId() {
        VerifiedIdentity identity=CURRENT.get();
        if(identity==null) throw new LoginFailure(401);
        identity.revalidateNow();
        return identity.userId();
    }
    public static Scope open(VerifiedIdentity identity) {
        VerifiedIdentity previous=CURRENT.get();set(identity);return () -> set(previous);
    }
    public static void requireConversation(String conversationId) {
        if (conversationId != null && conversationId.startsWith("user-")) {
            long owner=requireUserId();
            if (!conversationId.startsWith("user-"+owner+":")) throw new LoginFailure(401);
        } else if (get()!=null) {
            throw new LoginFailure(401);
        }
    }
    public interface Scope extends AutoCloseable { @Override void close(); }
}
