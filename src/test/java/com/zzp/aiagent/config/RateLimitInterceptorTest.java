package com.zzp.aiagent.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.security.VerifiedIdentity;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RateLimitInterceptorTest {
    private final RedisRateLimiter limiter=mock(RedisRateLimiter.class);
    private final RateLimitProperties properties=new RateLimitProperties(60_000,10,11,12,30,10);
    private final RateLimitInterceptor interceptor=new RateLimitInterceptor(limiter,new ObjectMapper(),properties);

    @Test void protectedChatUsesVerifiedUserAsPrimaryAndIpAsAuxiliary() throws Exception{
        var request=new MockHttpServletRequest("POST","/api/v1/ai/chat/stream");
        request.setRemoteAddr("10.0.0.5");
        request.setAttribute(VerifiedIdentity.ATTRIBUTE,new VerifiedIdentity(77,"token",()->{}));
        when(limiter.tryAcquire(anyString(),anyString(),anyInt())).thenReturn(true);

        assertThat(interceptor.preHandle(request,new MockHttpServletResponse(),new Object())).isTrue();
        verify(limiter).tryAcquire("user:77","chat",10);
        verify(limiter).tryAcquire("ip:10.0.0.5","chat",100);
    }

    @Test void unauthenticatedRequestFallsBackToIpOnly() throws Exception{
        var request=new MockHttpServletRequest("GET","/actuator/health");
        request.setRemoteAddr("10.0.0.6");
        when(limiter.tryAcquire("ip:10.0.0.6","default",30)).thenReturn(true);
        assertThat(interceptor.preHandle(request,new MockHttpServletResponse(),new Object())).isTrue();
        verify(limiter).tryAcquire("ip:10.0.0.6","default",30);
        verifyNoMoreInteractions(limiter);
    }
}
