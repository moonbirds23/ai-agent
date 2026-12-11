package com.zzp.aiagent.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.security.*;
import com.zzp.aiagent.common.ResultUtils;
import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;

@Configuration
@Profile("!test")
public class SecurityConfig {
    @Bean
    public org.springframework.security.core.userdetails.UserDetailsService noPasswordLogin() {
        return username -> { throw new org.springframework.security.core.userdetails.UsernameNotFoundException("仅支持共享token"); };
    }
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, CoreIdentityClient identity, ObjectMapper json) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ASYNC).authenticated()
                        .requestMatchers("/actuator/health","/actuator/health/**","/api/v1/ai-health").permitAll()
                        .requestMatchers("/api/v1/ai/**").authenticated()
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request,response,error) -> {
                            response.setStatus(401);response.setContentType("application/json;charset=UTF-8");
                            json.writeValue(response.getOutputStream(),ResultUtils.error(40100,"未登录或登录已失效"));
                        })
                        .accessDeniedHandler((request,response,error) -> {
                            response.setStatus(403);response.setContentType("application/json;charset=UTF-8");
                            json.writeValue(response.getOutputStream(),ResultUtils.error(40300,"禁止访问"));
                        }))
                .addFilterBefore(new SharedLoginFilter(identity,json),BasicAuthenticationFilter.class)
                .build();
    }
}
