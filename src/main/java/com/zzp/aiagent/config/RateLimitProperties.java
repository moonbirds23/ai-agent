package com.zzp.aiagent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

@ConfigurationProperties(prefix = "app.rate-limit")
public record RateLimitProperties(
        long windowMs,
        int chatLimit,
        int uploadLimit,
        int externalImageLimit,
        int defaultLimit,
        int auxiliaryIpMultiplier,
        boolean usageAdmissionEnabled,
        String admissionNamespaceVersion,
        long admissionLeaseTtlMs,
        int userTurnConcurrency,
        int defaultActionLimit,
        Map<String, Integer> actionLimits,
        int defaultProviderModelConcurrency,
        Map<String, Integer> providerModelConcurrency
) {
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public RateLimitProperties {
        if (windowMs <= 0) windowMs = 60_000;
        if (chatLimit <= 0) chatLimit = 10;
        if (uploadLimit <= 0) uploadLimit = 10;
        if (externalImageLimit <= 0) externalImageLimit = 30;
        if (defaultLimit <= 0) defaultLimit = 30;
        if (auxiliaryIpMultiplier <= 0) auxiliaryIpMultiplier = 10;
        if (admissionNamespaceVersion == null || admissionNamespaceVersion.isBlank()) {
            admissionNamespaceVersion = "v1";
        }
        if (admissionLeaseTtlMs <= 0) admissionLeaseTtlMs = 180_000;
        actionLimits = actionLimits == null ? Map.of() : Map.copyOf(actionLimits);
        providerModelConcurrency = providerModelConcurrency == null
                ? Map.of() : Map.copyOf(providerModelConcurrency);
    }

    /**
     * Compatibility constructor for the existing MVC rate limiter configuration and tests.
     * Usage admission remains disabled until its production limits are explicitly configured.
     */
    RateLimitProperties(long windowMs, int chatLimit, int uploadLimit,
                        int externalImageLimit, int defaultLimit,
                        int auxiliaryIpMultiplier) {
        this(windowMs, chatLimit, uploadLimit, externalImageLimit, defaultLimit,
                auxiliaryIpMultiplier, false, "v1", 180_000, 0, 0,
                Map.of(), 0, Map.of());
    }
}
