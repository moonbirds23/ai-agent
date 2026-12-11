package com.zzp.aiagent.usage.admission;

import com.zzp.aiagent.config.RateLimitProperties;
import com.zzp.aiagent.config.RedisRateLimiter;
import com.zzp.aiagent.usage.UsageAction;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UsageAdmissionServiceTest {

    private static final long NOW = 1_800_000_000_000L;
    private final RedisRateLimiter limiter = mock(RedisRateLimiter.class);

    @Test
    void acquiresAllThreeLimitsWithVersionedTtlKeys() {
        UsageAdmissionService service = service(properties(true));
        when(limiter.acquireAdmission(anyList(), eq(NOW), eq(7), eq(2), eq(3), anyString()))
                .thenReturn(new RedisRateLimiter.AdmissionScriptResult(1, NOW + 45_000));

        AdmissionLease lease = service.acquire(request(true));

        assertThat(lease.allowed()).isTrue();
        assertThat(lease.expiresAtMillis()).isEqualTo(NOW + 45_000);
        assertThat(lease.userLeaseKey()).startsWith("pai:usage-admission:v2:{g2-admission}:");
        assertThat(lease.providerLeaseKey()).startsWith("pai:usage-admission:v2:{g2-admission}:");
        assertThat(lease.userLeaseKey()).doesNotContain("secret prompt");
        assertThat(lease.leaseMember()).hasSize(64).doesNotContain("turn-secret");

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<String>> keys = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(limiter).acquireAdmission(keys.capture(), eq(NOW), eq(7), eq(2), eq(3),
                eq(lease.leaseMember()));
        assertThat(keys.getValue()).hasSize(3).allMatch(key -> key.contains("{g2-admission}"));
    }

    @Test
    void mapsAtomicRejectionsAndRetryTime() {
        UsageAdmissionService service = service(properties(true));
        when(limiter.acquireAdmission(anyList(), anyLong(), eq(7), eq(2), eq(3), anyString()))
                .thenReturn(new RedisRateLimiter.AdmissionScriptResult(2, NOW + 1_000))
                .thenReturn(new RedisRateLimiter.AdmissionScriptResult(3, NOW + 2_000))
                .thenReturn(new RedisRateLimiter.AdmissionScriptResult(4, NOW + 3_000));

        assertDecision(service.acquire(request(true)), AdmissionDecision.RATE_LIMITED, NOW + 1_000);
        assertDecision(service.acquire(request(true)), AdmissionDecision.USER_CONCURRENCY_LIMITED, NOW + 2_000);
        assertDecision(service.acquire(request(true)), AdmissionDecision.PROVIDER_CONCURRENCY_LIMITED, NOW + 3_000);
    }

    @Test
    void nestedActionReusesOuterUserConcurrencyButKeepsRateAndProviderLimits() {
        UsageAdmissionService service = service(properties(true));
        when(limiter.acquireNestedAdmission(anyList(), eq(NOW), eq(7), eq(3), anyString()))
                .thenReturn(new RedisRateLimiter.AdmissionScriptResult(1, NOW + 45_000));

        AdmissionLease lease = service.acquireNested(request(true));

        assertThat(lease.allowed()).isTrue();
        assertThat(lease.userLeaseKey()).isNull();
        verify(limiter).acquireNestedAdmission(anyList(), eq(NOW), eq(7), eq(3), eq(lease.leaseMember()));

        assertThat(service.release(lease)).isTrue();
        verify(limiter).releaseNestedAdmission(lease.providerLeaseKey(), lease.leaseMember());
        verify(limiter, never()).releaseAdmission(anyString(), anyString(), anyString());
    }

    @Test
    void paidRequestFailsClosedWhenRedisIsUnavailable() {
        UsageAdmissionService service = service(properties(true));
        when(limiter.acquireAdmission(anyList(), anyLong(), anyLongAsInt(), anyLongAsInt(),
                anyLongAsInt(), anyString())).thenThrow(new IllegalStateException("redis down"));

        AdmissionLease lease = service.acquire(request(true));

        assertThat(lease.allowed()).isFalse();
        assertThat(lease.decision()).isEqualTo(AdmissionDecision.DEPENDENCY_UNAVAILABLE);
    }

    @Test
    void nonPaidRequestMayBypassWhenConfiguredFailClosedOnlyForPaid() {
        UsageAdmissionService service = service(properties(true));
        when(limiter.acquireAdmission(anyList(), anyLong(), anyLongAsInt(), anyLongAsInt(),
                anyLongAsInt(), anyString())).thenThrow(new IllegalStateException("redis down"));

        AdmissionLease lease = service.acquire(request(false));

        assertThat(lease.decision()).isEqualTo(AdmissionDecision.BYPASSED);
        assertThat(lease.allowed()).isTrue();
    }

    @Test
    void missingProductionLimitsRejectPaidRequestsWithoutCallingRedis() {
        UsageAdmissionService service = service(properties(false));

        AdmissionLease lease = service.acquire(request(true));

        assertThat(lease.decision()).isEqualTo(AdmissionDecision.DISABLED);
        verify(limiter, never()).acquireAdmission(anyList(), anyLong(), anyLongAsInt(),
                anyLongAsInt(), anyLongAsInt(), anyString());
    }

    @Test
    void releaseIsIdempotentAndTtlCoversRedisFailure() {
        UsageAdmissionService service = service(properties(true));
        when(limiter.acquireAdmission(anyList(), anyLong(), anyLongAsInt(), anyLongAsInt(),
                anyLongAsInt(), anyString()))
                .thenReturn(new RedisRateLimiter.AdmissionScriptResult(1, NOW + 45_000));
        AdmissionLease lease = service.acquire(request(true));

        assertThat(service.release(lease)).isTrue();
        assertThat(service.release(lease)).isTrue();
        verify(limiter, org.mockito.Mockito.times(2)).releaseAdmission(
                lease.userLeaseKey(), lease.providerLeaseKey(), lease.leaseMember());

        doThrow(new IllegalStateException("redis down")).when(limiter)
                .releaseAdmission(lease.userLeaseKey(), lease.providerLeaseKey(), lease.leaseMember());
        assertThat(service.release(lease)).isFalse();
    }

    @Test
    void rejectsIncompleteOrCallerControlledIdentity() {
        UsageAdmissionService service = service(properties(true));
        assertThatThrownBy(() -> service.acquire(new AdmissionRequest(0, UsageAction.TEXT_CHAT,
                "zhipu", "glm", "lease", true))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.acquire(new AdmissionRequest(9, UsageAction.TEXT_CHAT,
                "zhipu", "glm", " ", true))).isInstanceOf(IllegalArgumentException.class);
    }

    private UsageAdmissionService service(RateLimitProperties properties) {
        return new UsageAdmissionService(limiter, properties,
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
    }

    private static RateLimitProperties properties(boolean enabled) {
        return new RateLimitProperties(60_000, 10, 10, 30, 30, 10,
                enabled, "v2", 45_000, 2, 5,
                Map.of("TEXT_CHAT", 7), 1,
                Map.of("ZHIPU_GLM-4-FLASH", 3));
    }

    private static AdmissionRequest request(boolean paid) {
        return new AdmissionRequest(42, UsageAction.TEXT_CHAT, "zhipu", "glm-4-flash",
                "turn-secret-lease", paid);
    }

    private static int anyLongAsInt() {
        return org.mockito.ArgumentMatchers.anyInt();
    }

    private static void assertDecision(AdmissionLease lease, AdmissionDecision decision,
                                       long retryAt) {
        assertThat(lease.allowed()).isFalse();
        assertThat(lease.decision()).isEqualTo(decision);
        assertThat(lease.retryAtMillis()).isEqualTo(retryAt);
    }
}
