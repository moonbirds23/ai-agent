package com.zzp.aiagent.controller;

import com.zzp.aiagent.common.BaseResponse;
import com.zzp.aiagent.common.ResultUtils;
import com.zzp.aiagent.common.ThrowUtils;
import com.zzp.aiagent.domain.template.StyleTemplateView;
import com.zzp.aiagent.domain.template.UserStyleTemplate;
import com.zzp.aiagent.domain.template.UserStyleTemplateDraft;
import com.zzp.aiagent.domain.template.UserStyleTemplatePatch;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.security.VerifiedIdentity;
import com.zzp.aiagent.service.StyleTemplateCatalog;
import com.zzp.aiagent.service.UserStyleTemplateService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 邀请制 Alpha 的模板契约入口（{@code /api/v1/ai/style-templates}）。
 *
 * <p>与遗留 {@link TemplateController}（{@code /template}，Stage D 已退役且被 SecurityConfig 拒绝）分开：
 * 这里只暴露 {@code /api/v1} 契约，并且把系统模板与个人模板统一成一个只读 VO。
 *
 * <table>
 *   <caption>接口</caption>
 *   <tr><td>GET</td><td>?source=all|system|mine</td><td>统一列表（默认 all）</td></tr>
 *   <tr><td>POST</td><td>/</td><td>创建本人模板</td></tr>
 *   <tr><td>PUT|PATCH</td><td>/{id}</td><td>更新本人模板，含启用/停用</td></tr>
 *   <tr><td>DELETE</td><td>/{id}</td><td>软删除本人模板</td></tr>
 * </table>
 *
 * <p>{@code {id}} 接受裸 UUID 或 {@code user:<uuid>}。无法解析、不属于本人、已删除、未启用（更新/删除时
 * 仅要求未删除）一律按不存在处理，响应不区分「不存在」与「不是你的」，避免枚举他人模板。
 * owner 永远来自服务端身份，请求体里没有也不接受 owner 字段。
 */
@Profile("!test")
@RestController
@RequestMapping("/api/v1/ai/style-templates")
@RequiredArgsConstructor
@Tag(name = "风格模板", description = "系统模板只读 + 个人模板 owner-scoped CRUD")
public class StyleTemplateController {

    private final StyleTemplateCatalog catalog;
    private final UserStyleTemplateService userStyleTemplates;

    @GetMapping
    @Operation(summary = "统一模板列表", description = "source=all|system|mine，默认 all；mine 含本人停用模板")
    public BaseResponse<List<StyleTemplateView>> list(
            @RequestParam(value = "source", required = false) String source) {
        long userId = VerifiedIdentity.current().userId();
        return ResultUtils.success(catalog.list(userId, source));
    }

    @PostMapping
    @Operation(summary = "创建个人模板", description = "owner 取自当前身份；每用户最多 20 个活动模板")
    public BaseResponse<StyleTemplateView> create(@RequestBody UserStyleTemplateDraft draft) {
        long userId = VerifiedIdentity.current().userId();
        UserStyleTemplate created = userStyleTemplates.create(userId, draft);
        return ResultUtils.success(StyleTemplateView.fromUser(created));
    }

    @RequestMapping(value = "/{id}", method = {RequestMethod.PUT, RequestMethod.PATCH})
    @Operation(summary = "更新个人模板", description = "同时处理启用/停用；只改传了的字段")
    public BaseResponse<StyleTemplateView> update(@PathVariable String id,
                                                  @RequestBody UserStyleTemplatePatch patch) {
        long userId = VerifiedIdentity.current().userId();
        UserStyleTemplate updated = userStyleTemplates.update(userId, requireTemplateId(id), patch);
        return ResultUtils.success(StyleTemplateView.fromUser(updated));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "软删除个人模板", description = "软删除后名称可复用；再读一律按不存在处理")
    public BaseResponse<Boolean> delete(@PathVariable String id) {
        long userId = VerifiedIdentity.current().userId();
        boolean deleted = userStyleTemplates.delete(userId, requireTemplateId(id));
        ThrowUtils.throwIf(!deleted, ErrorCode.RESOURCE_NOT_FOUND, "模板不存在");
        return ResultUtils.success(true);
    }

    /**
     * 解析路径中的模板 ID：接受裸 UUID 与 {@code user:<uuid>}。
     *
     * <p>形状非法与「不属于本人」返回同一个错误码，不给存在性信号。
     */
    private static UUID requireTemplateId(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.regionMatches(true, 0, UserStyleTemplate.REF_PREFIX, 0, UserStyleTemplate.REF_PREFIX.length())) {
            value = value.substring(UserStyleTemplate.REF_PREFIX.length()).trim();
        }
        return Optional.ofNullable(parseUuid(value))
                .orElseThrow(() -> new com.zzp.aiagent.exception.BusinessException(
                        ErrorCode.RESOURCE_NOT_FOUND, "模板不存在"));
    }

    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }
}
