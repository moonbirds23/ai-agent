package com.zzp.aiagent.controller;

import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.health.AdminSystemHealthFacade;
import com.zzp.aiagent.security.VerifiedIdentity;
import com.zzp.aiagent.usage.UsageAdminService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class AdminOperationsControllerTest {
    @AfterEach void cleanup(){RequestContextHolder.resetRequestAttributes();}

    @Test void ordinaryUserCannotReadUsageOrHealth() {
        var usage=mock(UsageAdminService.class);
        var health=mock(AdminSystemHealthFacade.class);
        authenticate("USER");
        assertThatThrownBy(()->new AdminUsageController(usage).query(null,null,null,1,20))
                .isInstanceOf(BusinessException.class).extracting("code").isEqualTo(40300);
        assertThatThrownBy(()->new AdminSystemHealthController(health).health())
                .isInstanceOf(BusinessException.class).extracting("code").isEqualTo(40300);
        verifyNoInteractions(usage,health);
    }

    private void authenticate(String role) {
        var request=new MockHttpServletRequest();
        request.setAttribute(VerifiedIdentity.ATTRIBUTE,
                new VerifiedIdentity(7,"redacted",role,()->{},java.time.Duration.ofMinutes(1)));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }
}
