package com.zzp.aiagent.usage.admission;

public enum AdmissionDecision {
    ALLOWED,
    RATE_LIMITED,
    USER_CONCURRENCY_LIMITED,
    PROVIDER_CONCURRENCY_LIMITED,
    DEPENDENCY_UNAVAILABLE,
    DISABLED,
    BYPASSED
}
