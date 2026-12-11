package com.zzp.aiagent.security;

import java.util.UUID;

/** Internal memory/history keys include the authenticated owner; external IDs remain UUIDs. */
public final class ConversationKeys {
    private ConversationKeys() {}
    public static String external(String id) {
        if(id==null) return UUID.randomUUID().toString();
        try {
            String canonical=UUID.fromString(id).toString();
            if(!canonical.equalsIgnoreCase(id)) throw new IllegalArgumentException();
            return canonical;
        } catch(IllegalArgumentException invalid) {
            throw new com.zzp.aiagent.exception.BusinessException(com.zzp.aiagent.exception.ErrorCode.PARAMS_ERROR,"会话ID必须为UUID");
        }
    }
    public static String owned(long userId,String externalId) {
        if(userId<=0) throw new LoginFailure(401);
        return "user-"+userId+":"+external(externalId);
    }
}

