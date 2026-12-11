package com.zzp.aiagent.health;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;
import java.net.URI;
import java.util.List;

@Configuration(proxyBeanMethods = false)
public class HealthConfiguration {
    public static final String CORE = "CORE";
    public static final String ZHIPU = "ZHIPU";
    public static final String TOKEN_HUB = "TOKENHUB";
    public static final String PEXELS = "PEXELS";

    @Bean
    PassiveDependencyHealthRegistry passiveDependencyHealthRegistry(
            @Value("${app.health.external-cache-ttl:PT1M}") Duration freshness) {
        return new PassiveDependencyHealthRegistry(
                List.of(CORE, ZHIPU, TOKEN_HUB, PEXELS), freshness, Clock.systemUTC());
    }

    @Bean("core")
    HealthIndicator coreHealthIndicator(PassiveDependencyHealthRegistry registry,
                                        @Value("${CORE_BASE_URL:http://localhost:8123}") URI baseUri,
                                        @Value("${app.health.probe-timeout:PT2S}") Duration timeout) {
        return new CoreServiceHealthIndicator(baseUri, timeout, registry);
    }

    @Bean("zhipu")
    HealthIndicator zhipuHealthIndicator(PassiveDependencyHealthRegistry registry) {
        return new PassiveDependencyHealthIndicator(ZHIPU, false, registry);
    }

    @Bean("tokenHub")
    HealthIndicator tokenHubHealthIndicator(PassiveDependencyHealthRegistry registry) {
        return new PassiveDependencyHealthIndicator(TOKEN_HUB, false, registry);
    }

    @Bean("pexels")
    HealthIndicator pexelsHealthIndicator(PassiveDependencyHealthRegistry registry) {
        return new PassiveDependencyHealthIndicator(PEXELS, false, registry);
    }
}
