package com.zzp.aiagent.config;

import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.dao.SaTokenDao;
import cn.dev33.satoken.dao.SaTokenDaoForRedisTemplate;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import java.time.Duration;

@Configuration
@Profile("!test")
public class SharedLoginConfig implements DisposableBean {
    private LettuceConnectionFactory authConnection;

    @jakarta.annotation.PostConstruct
    public void registerIdentityContext() {
        io.micrometer.context.ContextRegistry.getInstance().registerThreadLocalAccessor(
                com.zzp.aiagent.conversation.TurnExecutionContext.KEY,
                com.zzp.aiagent.conversation.TurnExecutionContext::get,
                com.zzp.aiagent.conversation.TurnExecutionContext::set,
                com.zzp.aiagent.conversation.TurnExecutionContext::clear);
        io.micrometer.context.ContextRegistry.getInstance().registerThreadLocalAccessor(
                com.zzp.aiagent.security.UserExecutionContext.KEY,
                com.zzp.aiagent.security.UserExecutionContext::get,
                com.zzp.aiagent.security.UserExecutionContext::set,
                com.zzp.aiagent.security.UserExecutionContext::clear);
    }

    @Bean
    @Primary
    public SaTokenConfig saTokenConfig() {
        return new SaTokenConfig().setTokenName("Authorization").setTokenPrefix("Bearer")
                .setTimeout(86400).setActiveTimeout(-1).setAutoRenew(false)
                .setIsConcurrent(true).setIsShare(false).setMaxLoginCount(12)
                .setIsReadHeader(true).setIsReadCookie(false).setIsReadBody(false)
                .setIsLog(false).setIsPrint(false);
    }

    @Bean
    @Primary
    public SaTokenDao sharedLoginDao(RedisProperties redis,
            @Value("${REDIS_AUTH_DATABASE:1}") int database) {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(redis.getHost(), redis.getPort());
        config.setDatabase(database);
        if (redis.getPassword() != null && !redis.getPassword().isBlank()) config.setPassword(redis.getPassword());
        if (redis.getUsername() != null) config.setUsername(redis.getUsername());
        authConnection = new LettuceConnectionFactory(config, LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofSeconds(3)).build());
        authConnection.afterPropertiesSet();
        authConnection.start();
        SaTokenDaoForRedisTemplate dao = new SaTokenDaoForRedisTemplate();
        dao.init(authConnection);
        return dao;
    }

    @Override
    public void destroy() {
        if (authConnection != null) authConnection.destroy();
    }
}
