package com.zzp.aiagent.health;

import java.time.Instant;

/** Deliberately contains no endpoint, credential, request, prompt, or provider payload. */
public record ComponentHealth(
        String component,
        ComponentStatus status,
        Instant checkedAt,
        Instant lastSuccessAt,
        HealthErrorCategory errorCategory,
        long cacheAge) {
}
