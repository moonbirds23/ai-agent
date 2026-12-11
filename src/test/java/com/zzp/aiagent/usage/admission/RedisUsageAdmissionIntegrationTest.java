package com.zzp.aiagent.usage.admission;

import com.zzp.aiagent.config.RateLimitProperties;
import com.zzp.aiagent.config.RedisRateLimiter;
import com.zzp.aiagent.usage.UsageAction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "RUN_EXTERNAL_REDIS_TESTS", matches = "true")
class RedisUsageAdmissionIntegrationTest {

    private static LettuceConnectionFactory connectionFactory;

    @BeforeAll
    static void connect() {
        connectionFactory = new LettuceConnectionFactory("127.0.0.1", 6379);
        connectionFactory.afterPropertiesSet();
        connectionFactory.start();
    }

    @AfterAll
    static void disconnect() {
        if (connectionFactory != null) connectionFactory.destroy();
    }

    @Test
    void enforcesRateUserAndProviderLimitsAndAllowsIdempotentRelease() throws Exception {
        StringRedisTemplate redis = new StringRedisTemplate(connectionFactory);
        redis.afterPropertiesSet();

        UsageAdmissionService rateService = service(redis, uniqueVersion(), 3_000, 3, 1, 3);
        AdmissionRequest first = request(1, "rate-1", "model-a");
        AdmissionLease firstLease = rateService.acquire(first);
        assertThat(firstLease.decision()).isEqualTo(AdmissionDecision.ALLOWED);
        assertThat(rateService.acquire(first).decision()).isEqualTo(AdmissionDecision.ALLOWED);
        assertThat(rateService.acquire(request(1, "rate-2", "model-a")).decision())
                .isEqualTo(AdmissionDecision.RATE_LIMITED);

        UsageAdmissionService userService = service(redis, uniqueVersion(), 3_000, 1, 5, 3);
        AdmissionLease userLease = userService.acquire(request(2, "user-1", "model-a"));
        assertThat(userService.acquire(request(2, "user-2", "model-b")).decision())
                .isEqualTo(AdmissionDecision.USER_CONCURRENCY_LIMITED);
        assertThat(userService.release(userLease)).isTrue();
        assertThat(userService.release(userLease)).isTrue();
        assertThat(userService.acquire(request(2, "user-2", "model-b")).decision())
                .isEqualTo(AdmissionDecision.ALLOWED);

        UsageAdmissionService providerService = service(redis, uniqueVersion(), 500, 3, 5, 1);
        providerService.acquire(request(3, "provider-1", "model-a"));
        assertThat(providerService.acquire(request(4, "provider-2", "model-a")).decision())
                .isEqualTo(AdmissionDecision.PROVIDER_CONCURRENCY_LIMITED);
        Thread.sleep(700);
        assertThat(providerService.acquire(request(4, "provider-2", "model-a")).decision())
                .isEqualTo(AdmissionDecision.ALLOWED);
    }

    private static UsageAdmissionService service(StringRedisTemplate redis, String version,
                                                  long leaseTtlMs, int userLimit,
                                                  int actionLimit, int providerLimit) {
        RateLimitProperties properties = new RateLimitProperties(1_000, 10, 10, 10, 10, 10,
                true, version, leaseTtlMs, userLimit, actionLimit, Map.of(),
                providerLimit, Map.of());
        return new UsageAdmissionService(new RedisRateLimiter(redis, properties), properties);
    }

    private static AdmissionRequest request(long userId, String leaseId, String model) {
        return new AdmissionRequest(userId, UsageAction.TEXT_CHAT, "provider-a", model,
                leaseId, true);
    }

    private static String uniqueVersion() {
        return "it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
