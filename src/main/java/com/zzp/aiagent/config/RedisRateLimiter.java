package com.zzp.aiagent.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * Redis 分布式滑动窗口限流器。
 * <p>
 * 使用 Lua 脚本保证原子性，适用于多实例部署场景。
 * 基于 sorted set：key = {@code rate_limit:<ip>:<path>}，
 * score = 毫秒时间戳，窗口外的记录先清理再统计。
 */
@Slf4j
@Component
@Profile("!test")
public class RedisRateLimiter {

    private final StringRedisTemplate redis;
    private final RateLimitProperties properties;

    private static final String KEY_PREFIX = "rate_limit:";

    /**
     * Lua 脚本：原子性地清理过期记录、添加当前请求、检查是否超限。
     * KEYS[1] — sorted set key
     * ARGV[1] — 窗口起始时间 (now - windowMs)
     * ARGV[2] — 当前时间戳 (now)
     * ARGV[3] — 限制数量
     * ARGV[4] — 窗口毫秒数 (用于 TTL)
     * 返回值：1 = 允许，0 = 拒绝
     */
    private static final String LUA_SCRIPT = """
            local key = KEYS[1]
            local windowStart = tonumber(ARGV[1])
            local now = tonumber(ARGV[2])
            local limit = tonumber(ARGV[3])
            local ttl = tonumber(ARGV[4])

            -- 清理窗口外的过期记录
            redis.call('ZREMRANGEBYSCORE', key, '-inf', windowStart)

            -- 统计窗口内请求数
            local count = redis.call('ZCARD', key)
            if count >= limit then
                return 0
            end

            -- 记录本次请求 + 设 TTL
            redis.call('ZADD', key, now, now .. ':' .. count)
            redis.call('PEXPIRE', key, ttl)
            return 1
            """;

    /**
     * Atomically admits one paid AI execution. All keys deliberately share a Redis Cluster
     * hash tag, because the provider limit is global and therefore cannot be sharded by user.
     * Existing lease members make retries idempotent. Expired leases are removed before limits
     * are checked, and no counter is changed on a rejected request.
     */
    private static final String ADMISSION_ACQUIRE_LUA = """
            local rateKey = KEYS[1]
            local userLeaseKey = KEYS[2]
            local providerLeaseKey = KEYS[3]
            local now = tonumber(ARGV[1])
            local windowMs = tonumber(ARGV[2])
            local leaseTtlMs = tonumber(ARGV[3])
            local actionLimit = tonumber(ARGV[4])
            local userLimit = tonumber(ARGV[5])
            local providerLimit = tonumber(ARGV[6])
            local leaseMember = ARGV[7]
            local expiresAt = now + leaseTtlMs

            redis.call('ZREMRANGEBYSCORE', rateKey, '-inf', now - windowMs)
            redis.call('ZREMRANGEBYSCORE', userLeaseKey, '-inf', now)
            redis.call('ZREMRANGEBYSCORE', providerLeaseKey, '-inf', now)

            if redis.call('ZSCORE', userLeaseKey, leaseMember)
                    and redis.call('ZSCORE', providerLeaseKey, leaseMember) then
                return {1, tonumber(redis.call('ZSCORE', userLeaseKey, leaseMember))}
            end

            local rateCount = redis.call('ZCARD', rateKey)
            if rateCount >= actionLimit then
                local oldest = redis.call('ZRANGE', rateKey, 0, 0, 'WITHSCORES')
                return {2, tonumber(oldest[2]) + windowMs}
            end

            local userCount = redis.call('ZCARD', userLeaseKey)
            if userCount >= userLimit then
                local oldest = redis.call('ZRANGE', userLeaseKey, 0, 0, 'WITHSCORES')
                return {3, tonumber(oldest[2])}
            end

            local providerCount = redis.call('ZCARD', providerLeaseKey)
            if providerCount >= providerLimit then
                local oldest = redis.call('ZRANGE', providerLeaseKey, 0, 0, 'WITHSCORES')
                return {4, tonumber(oldest[2])}
            end

            redis.call('ZADD', rateKey, now, leaseMember)
            redis.call('PEXPIRE', rateKey, windowMs * 2)
            redis.call('ZADD', userLeaseKey, expiresAt, leaseMember)
            redis.call('PEXPIRE', userLeaseKey, leaseTtlMs * 2)
            redis.call('ZADD', providerLeaseKey, expiresAt, leaseMember)
            redis.call('PEXPIRE', providerLeaseKey, leaseTtlMs * 2)
            return {1, expiresAt}
            """;

    private static final String ADMISSION_RELEASE_LUA = """
            local removedUser = redis.call('ZREM', KEYS[1], ARGV[1])
            local removedProvider = redis.call('ZREM', KEYS[2], ARGV[1])
            return removedUser + removedProvider
            """;

    /**
     * A paid action nested inside an already admitted turn reuses the turn's user-concurrency
     * slot. It still consumes its own action rate limit and provider/model concurrency slot.
     */
    private static final String NESTED_ADMISSION_ACQUIRE_LUA = """
            local rateKey = KEYS[1]
            local providerLeaseKey = KEYS[2]
            local now = tonumber(ARGV[1])
            local windowMs = tonumber(ARGV[2])
            local leaseTtlMs = tonumber(ARGV[3])
            local actionLimit = tonumber(ARGV[4])
            local providerLimit = tonumber(ARGV[5])
            local leaseMember = ARGV[6]
            local expiresAt = now + leaseTtlMs

            redis.call('ZREMRANGEBYSCORE', rateKey, '-inf', now - windowMs)
            redis.call('ZREMRANGEBYSCORE', providerLeaseKey, '-inf', now)

            if redis.call('ZSCORE', providerLeaseKey, leaseMember) then
                return {1, tonumber(redis.call('ZSCORE', providerLeaseKey, leaseMember))}
            end

            local rateCount = redis.call('ZCARD', rateKey)
            if rateCount >= actionLimit then
                local oldest = redis.call('ZRANGE', rateKey, 0, 0, 'WITHSCORES')
                return {2, tonumber(oldest[2]) + windowMs}
            end

            local providerCount = redis.call('ZCARD', providerLeaseKey)
            if providerCount >= providerLimit then
                local oldest = redis.call('ZRANGE', providerLeaseKey, 0, 0, 'WITHSCORES')
                return {4, tonumber(oldest[2])}
            end

            redis.call('ZADD', rateKey, now, leaseMember)
            redis.call('PEXPIRE', rateKey, windowMs * 2)
            redis.call('ZADD', providerLeaseKey, expiresAt, leaseMember)
            redis.call('PEXPIRE', providerLeaseKey, leaseTtlMs * 2)
            return {1, expiresAt}
            """;

    private final DefaultRedisScript<Long> script;
    private final DefaultRedisScript<List> admissionAcquireScript;
    private final DefaultRedisScript<List> nestedAdmissionAcquireScript;
    private final DefaultRedisScript<Long> admissionReleaseScript;

    public RedisRateLimiter(StringRedisTemplate redis, RateLimitProperties properties) {
        this.redis = redis;
        this.properties = properties;
        this.script = new DefaultRedisScript<>(LUA_SCRIPT, Long.class);
        this.admissionAcquireScript = new DefaultRedisScript<>(ADMISSION_ACQUIRE_LUA, List.class);
        this.nestedAdmissionAcquireScript = new DefaultRedisScript<>(NESTED_ADMISSION_ACQUIRE_LUA, List.class);
        this.admissionReleaseScript = new DefaultRedisScript<>(ADMISSION_RELEASE_LUA, Long.class);
    }

    /**
     * 检查是否允许本次请求。
     *
     * @param ip  客户端 IP
     * @param uri 请求路径
     * @return true = 放行，false = 限流拒绝
     */
    public boolean tryAcquire(String subject, String action, int limit) {
        String key = KEY_PREFIX + subject + ":" + action;
        long now = Instant.now().toEpochMilli();
        long windowStart = now - properties.windowMs();

        try {
            Long result = redis.execute(script, List.of(key),
                    String.valueOf(windowStart),
                    String.valueOf(now),
                    String.valueOf(limit),
                    String.valueOf(properties.windowMs() * 2)); // TTL 设为窗口的两倍，留余量
            boolean allowed = result != null && result == 1L;
            if (!allowed) {
                log.warn("[RateLimit] Redis 限流触发 subject={} action={} limit={}", subject, action, limit);
            }
            return allowed;
        } catch (Exception e) {
            // Redis 不可用时降级放行，避免阻断所有请求
            log.error("[RateLimit] Redis 不可用，降级放行 subject={} action={}", subject, action, e);
            return true;
        }
    }

    public AdmissionScriptResult acquireAdmission(List<String> keys, long nowMillis,
                                                   int actionLimit, int userLimit,
                                                   int providerLimit, String leaseMember) {
        List<?> result = redis.execute(admissionAcquireScript, keys,
                String.valueOf(nowMillis),
                String.valueOf(properties.windowMs()),
                String.valueOf(properties.admissionLeaseTtlMs()),
                String.valueOf(actionLimit),
                String.valueOf(userLimit),
                String.valueOf(providerLimit),
                leaseMember);
        if (result == null || result.size() < 2) {
            throw new IllegalStateException("Redis admission script returned no result");
        }
        return new AdmissionScriptResult(number(result.get(0)), number(result.get(1)));
    }

    public void releaseAdmission(String userLeaseKey, String providerLeaseKey,
                                 String leaseMember) {
        redis.execute(admissionReleaseScript, List.of(userLeaseKey, providerLeaseKey), leaseMember);
    }

    public AdmissionScriptResult acquireNestedAdmission(List<String> keys, long nowMillis,
                                                         int actionLimit, int providerLimit,
                                                         String leaseMember) {
        List<?> result = redis.execute(nestedAdmissionAcquireScript, keys,
                String.valueOf(nowMillis),
                String.valueOf(properties.windowMs()),
                String.valueOf(properties.admissionLeaseTtlMs()),
                String.valueOf(actionLimit),
                String.valueOf(providerLimit),
                leaseMember);
        if (result == null || result.size() < 2) {
            throw new IllegalStateException("Redis nested admission script returned no result");
        }
        return new AdmissionScriptResult(number(result.get(0)), number(result.get(1)));
    }

    public void releaseNestedAdmission(String providerLeaseKey, String leaseMember) {
        redis.opsForZSet().remove(providerLeaseKey, leaseMember);
    }

    private static long number(Object value) {
        if (value instanceof Number number) return number.longValue();
        return Long.parseLong(String.valueOf(value));
    }

    public record AdmissionScriptResult(long status, long retryAtMillis) {
    }

}
