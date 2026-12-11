package com.zzp.aiagent.controller;

import com.zzp.aiagent.common.BaseResponse;
import com.zzp.aiagent.common.ResultUtils;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.health.AdminSystemHealthFacade;
import com.zzp.aiagent.health.ComponentHealth;
import com.zzp.aiagent.health.ComponentStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@Profile("!test")
@RequestMapping("/api/v1/ai/admin/system/health")
@RequiredArgsConstructor
public class AdminSystemHealthController {
    private final AdminSystemHealthFacade health;
    public record SystemHealth(ComponentStatus status, List<ComponentHealth> components) {}

    @GetMapping
    public BaseResponse<SystemHealth> health() {
        var identity = com.zzp.aiagent.security.VerifiedIdentity.current();
        if (!identity.isAdmin()) throw new BusinessException(40300, "无管理员权限");
        List<ComponentHealth> components = health.components();
        return ResultUtils.success(new SystemHealth(health.aggregateStatus(), components));
    }
}
