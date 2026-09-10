package com.zzp.aiagent.health;

import com.zzp.aiagent.exception.BusinessException;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

import java.util.Locale;

@Aspect
@Component
public class ExternalDependencyObservationAspect {
    private final PassiveDependencyHealthRegistry registry;

    public ExternalDependencyObservationAspect(PassiveDependencyHealthRegistry registry) {
        this.registry = registry;
    }

    @Around("execution(public * com.zzp.aiagent.core.CorePictureClient.*(..)) || "
            + "execution(public * com.zzp.aiagent.core.CoreContentSafetyClient.*(..))")
    public Object core(ProceedingJoinPoint invocation) throws Throwable {
        return observe(HealthConfiguration.CORE, invocation);
    }

    @Around("execution(public * com.zzp.aiagent.api.zhipu.ZhipuVisionAnalysisService.analyze(..)) || "
            + "execution(public * com.zzp.aiagent.api.zhipu.ZhipuImageGenerationService.generate(..))")
    public Object zhipu(ProceedingJoinPoint invocation) throws Throwable {
        return observe(HealthConfiguration.ZHIPU, invocation);
    }

    @Around("execution(public * com.zzp.aiagent.domain.pexels.PexelsPhotoServiceImpl.*(..))")
    public Object pexels(ProceedingJoinPoint invocation) throws Throwable {
        return observe(HealthConfiguration.PEXELS, invocation);
    }

    private Object observe(String component, ProceedingJoinPoint invocation) throws Throwable {
        try {
            Object result = invocation.proceed();
            registry.success(component);
            return result;
        } catch (Throwable failure) {
            registry.failure(component, classify(failure));
            throw failure;
        }
    }

    static HealthErrorCategory classify(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            String type = current.getClass().getSimpleName().toLowerCase(Locale.ROOT);
            if (type.contains("timeout") || type.contains("timedout")) return HealthErrorCategory.TIMEOUT;
            if (type.contains("connect") || type.contains("socket")) return HealthErrorCategory.CONNECTION;
            if (current instanceof BusinessException business) {
                return switch (business.getCode()) {
                    case 50000 -> HealthErrorCategory.AUTHENTICATION;
                    case 50001, 42900, 42901 -> HealthErrorCategory.RATE_LIMIT;
                    case 50002 -> HealthErrorCategory.TIMEOUT;
                    default -> HealthErrorCategory.UPSTREAM;
                };
            }
        }
        return HealthErrorCategory.UNKNOWN;
    }
}
