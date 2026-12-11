package com.zzp.aiagent.usage;

import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;

import java.time.Instant;

public class UsageLimitException extends BusinessException {
    private final LimitDetails details;
    public UsageLimitException(ErrorCode code, String limitType, boolean retryable, Instant retryAt,
                               boolean queryOriginalTurn, String message) {
        super(code, message);
        this.details = new LimitDetails(limitType, retryable, retryAt, queryOriginalTurn);
    }
    public LimitDetails details() { return details; }
    public record LimitDetails(String limitType, boolean retryable, Instant retryAt, boolean queryOriginalTurn) {}
}
