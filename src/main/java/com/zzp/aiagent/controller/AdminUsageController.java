package com.zzp.aiagent.controller;

import com.zzp.aiagent.common.BaseResponse;
import com.zzp.aiagent.common.ResultUtils;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.usage.UsageAction;
import com.zzp.aiagent.security.VerifiedIdentity;
import com.zzp.aiagent.usage.UsageAdminService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

@RestController
@Profile("!test")
@RequestMapping("/api/v1/ai/admin/usage")
@RequiredArgsConstructor
public class AdminUsageController {
    private final UsageAdminService usage;

    /**
     * Money is integer micro-units, never a float. The raw JSON number is carried as BigDecimal and
     * narrowed exactly, so 1.5 is a 400 instead of being silently truncated to 1 by Jackson coercion.
     */
    public record AdjustRequest(BigDecimal unitsDelta, BigDecimal costMicrosDelta, String reason,
                                String idempotencyKey) {}

    @GetMapping
    public BaseResponse<UsageAdminService.UsagePage> query(
            @RequestParam(required=false) Instant from,
            @RequestParam(required=false) Instant to,
            @RequestParam(required=false) UsageAction action,
            @RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="20") int pageSize) {
        requireAdmin();
        Instant end = to == null ? Instant.now() : to;
        Instant start = from == null ? end.minus(7, ChronoUnit.DAYS) : from;
        if (!start.isBefore(end)) throw new BusinessException(40000, "时间范围无效");
        return ResultUtils.success(usage.query(start, end, action, page, pageSize));
    }

    @PostMapping("/{reservationId}/adjust")
    public BaseResponse<UsageAdminService.Adjustment> adjust(
            @PathVariable long reservationId,
            @RequestBody AdjustRequest request) {
        requireAdmin();
        if (request == null) throw new BusinessException(40000, "请求体不能为空");
        return ResultUtils.success(usage.adjust(reservationId, microUnits(request.unitsDelta(), "unitsDelta"),
                microUnits(request.costMicrosDelta(), "costMicrosDelta"), request.reason(), request.idempotencyKey()));
    }

    private static Long microUnits(BigDecimal value, String field) {
        if (value == null) return null;
        try {
            return value.longValueExact();
        } catch (ArithmeticException notAnIntegerOrTooLarge) {
            throw new BusinessException(40000, field + " 必须是整数微元，不接受小数或超出范围的数值");
        }
    }

    private static void requireAdmin() {
        if (!VerifiedIdentity.current().isAdmin()) throw new BusinessException(40300, "无管理员权限");
    }
}
