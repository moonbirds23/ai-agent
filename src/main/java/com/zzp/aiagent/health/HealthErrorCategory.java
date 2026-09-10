package com.zzp.aiagent.health;

public enum HealthErrorCategory {
    AUTHENTICATION,
    RATE_LIMIT,
    TIMEOUT,
    CONNECTION,
    CONFIGURATION,
    UPSTREAM,
    STALE,
    UNKNOWN
}
