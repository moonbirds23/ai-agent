package com.zzp.aiagent.usage.admission;

import com.zzp.aiagent.config.RateLimitProperties;
import com.zzp.aiagent.config.RedisRateLimiter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Slf4j
@Service
@Profile("!test")
public class UsageAdmissionService {

    private static final String CLUSTER_SLOT = "{g2-admission}";

    private final RedisRateLimiter rateLimiter;
    private final RateLimitProperties properties;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public UsageAdmissionService(RedisRateLimiter rateLimiter, RateLimitProperties properties) {
        this(rateLimiter, properties, Clock.systemUTC());
    }

    UsageAdmissionService(RedisRateLimiter rateLimiter, RateLimitProperties properties, Clock clock) {
        this.rateLimiter = rateLimiter;
        this.properties = properties;
        this.clock = clock;
    }

    public AdmissionLease acquire(AdmissionRequest request) {
        validate(request);
        if (!properties.usageAdmissionEnabled()) {
            return unavailable(request, AdmissionDecision.DISABLED);
        }

        String action = request.action().name();
        String provider = normalize(request.provider());
        String model = normalize(request.model());
        int actionLimit = configuredLimit(properties.actionLimits(), action,
                properties.defaultActionLimit());
        int providerLimit = providerLimit(provider, model);
        int userLimit = properties.userTurnConcurrency();
        if (actionLimit <= 0 || userLimit <= 0 || providerLimit <= 0) {
            return unavailable(request, AdmissionDecision.DISABLED);
        }

        String prefix = "pai:usage-admission:" + safeVersion(properties.admissionNamespaceVersion())
                + ":" + CLUSTER_SLOT + ":";
        String user = Long.toString(request.userId());
        String rateKey = prefix + "rate:user:" + user + ":action:" + component(action);
        String userLeaseKey = prefix + "lease:user:" + user;
        String providerLeaseKey = prefix + "lease:provider:" + component(provider)
                + ":model:" + component(model);
        String member = digest(request.leaseId());

        try {
            RedisRateLimiter.AdmissionScriptResult result = rateLimiter.acquireAdmission(
                    List.of(rateKey, userLeaseKey, providerLeaseKey), clock.millis(),
                    actionLimit, userLimit, providerLimit, member);
            AdmissionDecision decision = switch ((int) result.status()) {
                case 1 -> AdmissionDecision.ALLOWED;
                case 2 -> AdmissionDecision.RATE_LIMITED;
                case 3 -> AdmissionDecision.USER_CONCURRENCY_LIMITED;
                case 4 -> AdmissionDecision.PROVIDER_CONCURRENCY_LIMITED;
                default -> AdmissionDecision.DEPENDENCY_UNAVAILABLE;
            };
            return new AdmissionLease(decision, request.leaseId(),
                    decision == AdmissionDecision.ALLOWED ? result.retryAtMillis() : 0,
                    decision == AdmissionDecision.ALLOWED ? 0 : result.retryAtMillis(),
                    userLeaseKey, providerLeaseKey, member);
        } catch (RuntimeException e) {
            log.error("[UsageAdmission] Redis acquisition failed action={} provider={} model={}",
                    action, provider, model, e);
            return unavailable(request, AdmissionDecision.DEPENDENCY_UNAVAILABLE);
        }
    }

    /**
     * Admit a provider call that belongs to an already admitted turn. The outer turn owns the
     * user-concurrency lease; this nested action keeps its independent action-rate and provider
     * concurrency checks so changing tools cannot bypass cost controls.
     */
    public AdmissionLease acquireNested(AdmissionRequest request) {
        validate(request);
        if (!properties.usageAdmissionEnabled()) return unavailable(request, AdmissionDecision.DISABLED);

        String action = request.action().name();
        String provider = normalize(request.provider());
        String model = normalize(request.model());
        int actionLimit = configuredLimit(properties.actionLimits(), action, properties.defaultActionLimit());
        int providerLimit = providerLimit(provider, model);
        if (actionLimit <= 0 || providerLimit <= 0) return unavailable(request, AdmissionDecision.DISABLED);

        String prefix = "pai:usage-admission:" + safeVersion(properties.admissionNamespaceVersion())
                + ":" + CLUSTER_SLOT + ":";
        String user = Long.toString(request.userId());
        String rateKey = prefix + "rate:user:" + user + ":action:" + component(action);
        String providerLeaseKey = prefix + "lease:provider:" + component(provider)
                + ":model:" + component(model);
        String member = digest(request.leaseId());
        try {
            RedisRateLimiter.AdmissionScriptResult result = rateLimiter.acquireNestedAdmission(
                    List.of(rateKey, providerLeaseKey), clock.millis(), actionLimit, providerLimit, member);
            AdmissionDecision decision = switch ((int) result.status()) {
                case 1 -> AdmissionDecision.ALLOWED;
                case 2 -> AdmissionDecision.RATE_LIMITED;
                case 4 -> AdmissionDecision.PROVIDER_CONCURRENCY_LIMITED;
                default -> AdmissionDecision.DEPENDENCY_UNAVAILABLE;
            };
            return new AdmissionLease(decision, request.leaseId(),
                    decision == AdmissionDecision.ALLOWED ? result.retryAtMillis() : 0,
                    decision == AdmissionDecision.ALLOWED ? 0 : result.retryAtMillis(),
                    null, providerLeaseKey, member);
        } catch (RuntimeException e) {
            log.error("[UsageAdmission] Nested Redis acquisition failed action={} provider={} model={}",
                    action, provider, model, e);
            return unavailable(request, AdmissionDecision.DEPENDENCY_UNAVAILABLE);
        }
    }

    /** Release is deliberately idempotent; a missing or expired member is a successful no-op. */
    public boolean release(AdmissionLease lease) {
        if (lease == null || lease.decision() != AdmissionDecision.ALLOWED) return true;
        try {
            if (lease.userLeaseKey() == null) {
                rateLimiter.releaseNestedAdmission(lease.providerLeaseKey(), lease.leaseMember());
            } else {
                rateLimiter.releaseAdmission(lease.userLeaseKey(), lease.providerLeaseKey(), lease.leaseMember());
            }
            return true;
        } catch (RuntimeException e) {
            // The lease TTL is the safety net. Persistent reservations must be reconciled separately.
            log.error("[UsageAdmission] Redis lease release failed", e);
            return false;
        }
    }

    private AdmissionLease unavailable(AdmissionRequest request, AdmissionDecision paidDecision) {
        AdmissionDecision decision = request.paidRequest()
                ? paidDecision : AdmissionDecision.BYPASSED;
        return new AdmissionLease(decision, request.leaseId(), 0, 0,
                null, null, null);
    }

    private int providerLimit(String provider, String model) {
        Map<String, Integer> limits = properties.providerModelConcurrency();
        Integer exact = caseInsensitive(limits, provider + "_" + model);
        if (exact != null) return exact;
        Integer providerWide = caseInsensitive(limits, provider);
        return providerWide == null ? properties.defaultProviderModelConcurrency() : providerWide;
    }

    private static int configuredLimit(Map<String, Integer> limits, String key, int fallback) {
        Integer configured = caseInsensitive(limits, key);
        return configured == null ? fallback : configured;
    }

    private static Integer caseInsensitive(Map<String, Integer> values, String key) {
        for (Map.Entry<String, Integer> entry : values.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key)) return entry.getValue();
        }
        return null;
    }

    private static void validate(AdmissionRequest request) {
        if (request == null || request.userId() <= 0 || request.action() == null
                || blank(request.provider()) || blank(request.model()) || blank(request.leaseId())) {
            throw new IllegalArgumentException("Complete server-derived admission identity is required");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String normalize(String value) {
        return value.trim().toUpperCase(Locale.ROOT);
    }

    private static String safeVersion(String version) {
        String normalized = version.trim();
        if (!normalized.matches("[A-Za-z0-9_-]{1,24}")) {
            throw new IllegalArgumentException("Invalid Redis admission namespace version");
        }
        return normalized;
    }

    private static String component(String value) {
        return digest(value).substring(0, 24);
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
