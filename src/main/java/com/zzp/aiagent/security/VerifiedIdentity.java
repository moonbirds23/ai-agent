package com.zzp.aiagent.security;

public final class VerifiedIdentity {
    public static final String ATTRIBUTE = VerifiedIdentity.class.getName();
    private final long userId;
    private final String token;
    private final Runnable validation;
    private final String role;
    private final long refreshNanos;
    private volatile long validUntilNanos;
    public VerifiedIdentity(long userId, String token, Runnable validation) {
        this(userId,token,"USER",validation,java.time.Duration.ZERO);
    }
    public VerifiedIdentity(long userId,String token,Runnable validation,java.time.Duration refreshInterval) {
        this(userId,token,"USER",validation,refreshInterval);
    }
    public VerifiedIdentity(long userId,String token,String role,Runnable validation,java.time.Duration refreshInterval) {
        this.userId=userId;this.token=token;this.role=role==null?"USER":role;this.validation=validation;
        this.refreshNanos=Math.max(0,refreshInterval.toNanos());
        this.validUntilNanos=System.nanoTime()+refreshNanos;
    }
    /** Revalidate at most once per configured freshness window. */
    public void revalidate() {
        long now=System.nanoTime();
        if(now<validUntilNanos)return;
        synchronized(this){
            now=System.nanoTime();
            if(now<validUntilNanos)return;
            try{validation.run();validUntilNanos=System.nanoTime()+refreshNanos;}
            catch(RuntimeException failure){validUntilNanos=0;throw failure;}
        }
    }
    /** Force a current-state check before a paid call or durable resource write. */
    public void revalidateNow() {
        synchronized(this){
            try{validation.run();validUntilNanos=System.nanoTime()+refreshNanos;}
            catch(RuntimeException failure){validUntilNanos=0;throw failure;}
        }
    }
    public long userId() { return userId; }
    public String token() { return token; }
    public String role() { return role; }
    public boolean isAdmin() { return "ADMIN".equals(role); }
    @Override public String toString() { return "VerifiedIdentity[userId=" + userId + "]"; }
    public static VerifiedIdentity current() {
        var attributes=org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attributes instanceof org.springframework.web.context.request.ServletRequestAttributes servlet &&
                servlet.getRequest().getAttribute(ATTRIBUTE) instanceof VerifiedIdentity identity) return identity;
        throw new LoginFailure(401);
    }
}
