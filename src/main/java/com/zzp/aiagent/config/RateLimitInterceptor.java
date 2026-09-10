package com.zzp.aiagent.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.common.BaseResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 速率限制拦截器，委托 {@link RedisRateLimiter} 做分布式滑动窗口限流。
 * <p>
 * 不同接口不同限制：
 * <ul>
 *   <li>/api/chat           → 10 次/分钟</li>
 *   <li>/api/gallery/upload → 10 次/分钟</li>
 *   <li>其他                 → 30 次/分钟</li>
 * </ul>
 * Redis 不可用时降级放行，避免单点故障阻断所有请求。
 */
@Component
@Profile("!test")
@Slf4j
public class RateLimitInterceptor implements HandlerInterceptor {

    private final RedisRateLimiter rateLimiter;
    private final ObjectMapper objectMapper;
    private final RateLimitProperties properties;

    private static final int RATE_LIMIT_CODE = 42900;

    public RateLimitInterceptor(RedisRateLimiter rateLimiter, ObjectMapper objectMapper,
                                RateLimitProperties properties) {
        this.rateLimiter = rateLimiter;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response,
                             Object handler) throws Exception {
        String uri = request.getRequestURI();
        String action = action(uri);
        int limit = limit(action);
        Object accepted = request.getAttribute(com.zzp.aiagent.security.VerifiedIdentity.ATTRIBUTE);
        String ip = request.getRemoteAddr();
        boolean allowed;
        if (accepted instanceof com.zzp.aiagent.security.VerifiedIdentity identity) {
            // Authentication is completed by SharedLoginFilter before MVC
            // interceptors run. Never trust a caller-supplied user header.
            allowed = rateLimiter.tryAcquire("user:" + identity.userId(), action, limit)
                    && rateLimiter.tryAcquire("ip:" + ip, action,
                    Math.multiplyExact(limit, properties.auxiliaryIpMultiplier()));
        } else {
            allowed = rateLimiter.tryAcquire("ip:" + ip, action, limit);
        }

        if (allowed) {
            return true;
        }

        response.setStatus(429);
        response.setContentType("application/json;charset=UTF-8");
        BaseResponse<Void> errorResp = new BaseResponse<>(
                RATE_LIMIT_CODE, null, "请求过于频繁，请稍后再试");
        response.getWriter().write(objectMapper.writeValueAsString(errorResp));
        return false;
    }

    private String action(String uri) {
        if (uri != null && uri.startsWith("/api/v1/ai/chat")) return "chat";
        if (uri != null && uri.startsWith("/api/v1/ai/gallery") && uri.contains("upload")) return "upload";
        if (uri != null && uri.startsWith("/api/v1/ai/external-images")) return "external-image";
        return "default";
    }

    private int limit(String action) {
        return switch (action) {
            case "chat" -> properties.chatLimit();
            case "upload" -> properties.uploadLimit();
            case "external-image" -> properties.externalImageLimit();
            default -> properties.defaultLimit();
        };
    }
}
