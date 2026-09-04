package com.zzp.aiagent.security;

public final class VerifiedIdentity {
    public static final String ATTRIBUTE = VerifiedIdentity.class.getName();
    private final long userId;
    private final String token;
    private final Runnable validation;
    public VerifiedIdentity(long userId, String token, Runnable validation) { this.userId=userId; this.token=token; this.validation=validation; }
    public void revalidate() { validation.run(); }
    public long userId() { return userId; }
    public String token() { return token; }
    @Override public String toString() { return "VerifiedIdentity[userId=" + userId + "]"; }
    public static VerifiedIdentity current() {
        var attributes=org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attributes instanceof org.springframework.web.context.request.ServletRequestAttributes servlet &&
                servlet.getRequest().getAttribute(ATTRIBUTE) instanceof VerifiedIdentity identity) return identity;
        throw new LoginFailure(401);
    }
}
