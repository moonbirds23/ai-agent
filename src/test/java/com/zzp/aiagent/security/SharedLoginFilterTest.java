package com.zzp.aiagent.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class SharedLoginFilterTest {

    @AfterEach
    void clearContext() {
        UserExecutionContext.clear();
        SecurityContextHolder.clearContext();
    }

    @Test
    void asyncDispatchReusesAcceptedIdentityAndRestoresSecurityContexts() throws Exception {
        CoreIdentityClient identityClient = mock(CoreIdentityClient.class);
        AtomicBoolean chainCalled = new AtomicBoolean();
        VerifiedIdentity accepted = new VerifiedIdentity(42, "test-token", () -> {});
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRequestURI("/api/v1/ai/chat/stream");
        request.setDispatcherType(DispatcherType.ASYNC);
        request.setAttribute(VerifiedIdentity.ATTRIBUTE, accepted);

        new SharedLoginFilter(identityClient, new ObjectMapper()).doFilter(
                request, new MockHttpServletResponse(), (req, response) -> {
                    chainCalled.set(true);
                    assertThat(UserExecutionContext.requireUserId()).isEqualTo(42);
                    assertThat(SecurityContextHolder.getContext().getAuthentication().isAuthenticated()).isTrue();
                });

        assertThat(chainCalled).isTrue();
        assertThat(UserExecutionContext.get()).isNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verifyNoInteractions(identityClient);
    }
}
