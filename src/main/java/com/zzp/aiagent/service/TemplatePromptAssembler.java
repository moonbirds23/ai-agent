package com.zzp.aiagent.service;

import com.zzp.aiagent.core.CoreContentSafetyClient;
import com.zzp.aiagent.domain.template.StyleTemplateView;
import com.zzp.aiagent.domain.template.TemplateInputPolicy;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.chat.ReferenceBinding;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * 最终 prompt 合并组件：<b>模板 prompt + 用户 prompt + 参考角色说明</b> -> 一段最终文本。
 *
 * <p><b>文生图与参考生图共用同一个组件</b>，两条链路只允许在调用参数上不同（是否携带 bindings），
 * 不允许各自实现一份拼接逻辑，否则「模板 + 参考图」的组合会在两条链路上漂移。
 *
 * <p>合并规则固定且可解释（段落之间用 {@code \n} 连接，空段落跳过）：
 * <ol>
 *   <li>风格模板段（仅在 templateRef 解析成功时出现）：
 *       {@code 风格模板【<name>】：<templatePrompt>}；</li>
 *   <li>用户需求段：无模板时就是用户输入原文（保持历史行为不变），
 *       有模板时为 {@code 用户需求：<userPrompt>}；</li>
 *   <li>参考图段（仅在携带 bindings 时出现，属于参考生图）：
 *       {@code 参考图说明：} 后每张一行，按顺序说明角色语义；只写序号与角色，
 *       <b>绝不写入 pictureId</b>，避免内部 ID 进入供应商请求与日志。</li>
 * </ol>
 *
 * <p><b>审核顺序是硬约束</b>：合并结果必须先经 core TMS（{@code scene=AI_PROMPT}）判定，
 * {@code BLOCK}/{@code REVIEW}/{@code ERROR} 一律终止。调用方必须使用
 * {@link #assembleAndReview} 或 {@link #assembleReviewThenExecute}，把额度预占与供应商调用
 * 放进「审核之后」的回调里；只要审核没 PASS，供应商调用次数必须为 0。
 *
 * <p>模板引用不可解析（他人 UUID、已删除、停用、未知 code、非法形状）时按「没有模板」处理，
 * 不抛异常也不区分原因：抛出可区分的错误会让调用方枚举他人资源。
 */
@Service
@Profile("!test")
@Slf4j
public class TemplatePromptAssembler {

    /** 合并后最终文本的长度上限（模板 2000 + 用户输入 10000 的保守封顶）。 */
    public static final int MAX_MERGED_LENGTH = 12000;

    private static final String TEMPLATE_SEGMENT = "风格模板【%s】：%s";
    private static final String USER_SEGMENT = "用户需求：%s";
    private static final String REFERENCE_HEADER = "参考图说明：";

    private final StyleTemplateCatalog catalog;
    private final CoreContentSafetyClient safety;

    public TemplatePromptAssembler(StyleTemplateCatalog catalog, CoreContentSafetyClient safety) {
        this.catalog = catalog;
        this.safety = safety;
    }

    /**
     * 只合并、不审核。仅用于需要先看合并结果的场景（例如调试、单测）；
     * 真实生成链路必须调用 {@link #assembleAndReview}。
     *
     * @param ownerUserId 当前登录用户；系统模板与 owner 无关，个人模板必须是本人
     * @param templateRef 模板引用 {@code system:<code>}/{@code user:<uuid>}，兼容旧裸系统 code；可空
     * @param userPrompt  用户原始输入；可空，但合并结果不能为空
     * @param bindings    参考图绑定；可空（文生图）
     */
    public AssembledPrompt assemble(long ownerUserId, String templateRef, String userPrompt,
                                    List<ReferenceBinding> bindings) {
        List<ReferenceBinding> normalizedBindings = bindings == null ? List.of() : List.copyOf(bindings);

        Optional<StyleTemplateView> template = resolveTemplate(ownerUserId, templateRef);
        String trimmedUserPrompt = userPrompt == null ? "" : userPrompt.trim();

        List<String> segments = new ArrayList<>(3);
        template.ifPresent(view -> segments.add(TEMPLATE_SEGMENT.formatted(view.name(), view.prompt())));
        if (!trimmedUserPrompt.isEmpty()) {
            segments.add(template.isPresent()
                    ? USER_SEGMENT.formatted(trimmedUserPrompt)
                    : trimmedUserPrompt);
        }
        String referenceSegment = describeReferences(normalizedBindings);
        if (referenceSegment != null) {
            segments.add(referenceSegment);
        }

        String positive = String.join("\n", segments).trim();
        if (positive.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "最终 prompt 不能为空");
        }
        if (positive.length() > MAX_MERGED_LENGTH) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    "合并后的 prompt 超过 " + MAX_MERGED_LENGTH + " 字符限制");
        }

        return new AssembledPrompt(
                template.map(StyleTemplateView::ref).orElse(null),
                positive,
                template.map(StyleTemplateView::negativePrompt).orElse(null),
                template.map(StyleTemplateView::suggestedDimensions).orElse(null),
                normalizedBindings,
                template.isPresent());
    }

    /**
     * 合并 + core TMS 审核；只有审核 PASS 才返回。
     *
     * <p>审核不通过时抛出 {@code CONTENT_BLOCKED}/{@code CONTENT_REVIEW_REQUIRED}/
     * {@code SAFETY_SERVICE_UNAVAILABLE}，调用方不可能在返回后误调供应商。
     *
     * @param subjectRef     审核主体引用（用于审计与幂等），与图片链路的 turnId 口径一致
     * @param idempotencyKey 审核幂等键，必须非空
     */
    public AssembledPrompt assembleAndReview(long ownerUserId, String templateRef, String userPrompt,
                                             List<ReferenceBinding> bindings,
                                             String subjectRef, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "prompt 审核必须携带幂等键");
        }
        AssembledPrompt assembled = assemble(ownerUserId, templateRef, userPrompt, bindings);
        safety.requireSafeText(assembled.positive(), subjectRef, idempotencyKey);
        return assembled;
    }

    /**
     * 合并 -> 审核 -> 执行。把「审核通过之后才能发生的事」（额度预占、供应商调用、结果保存）
     * 放进 {@code afterReview}，用结构保证顺序：审核未 PASS 时回调不会被执行。
     *
     * <p>这是文生图与参考生图共用的编排入口；本方法自身不做额度、不调供应商。
     */
    public <T> T assembleReviewThenExecute(long ownerUserId, String templateRef, String userPrompt,
                                           List<ReferenceBinding> bindings,
                                           String subjectRef, String idempotencyKey,
                                           Function<AssembledPrompt, T> afterReview) {
        if (afterReview == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "审核后的执行回调不能为空");
        }
        AssembledPrompt assembled = assembleAndReview(
                ownerUserId, templateRef, userPrompt, bindings, subjectRef, idempotencyKey);
        return afterReview.apply(assembled);
    }

    /**
     * 解析模板并做一次危险输入复检。
     *
     * <p>模板可能是策略收紧之前写入的，因此生成期不能只信写入期校验：这里再跑一遍
     * {@link TemplateInputPolicy#rejectDangerous}，命中即拒绝，不进入供应商链路。
     */
    private Optional<StyleTemplateView> resolveTemplate(long ownerUserId, String templateRef) {
        Optional<StyleTemplateView> resolved = catalog.resolve(ownerUserId, templateRef);
        resolved.ifPresent(view -> {
            TemplateInputPolicy.rejectDangerous("模板名称", view.name());
            TemplateInputPolicy.rejectDangerous("模板 prompt", view.prompt());
            TemplateInputPolicy.rejectDangerous("负向 prompt", view.negativePrompt());
        });
        if (resolved.isEmpty() && templateRef != null && !templateRef.isBlank()) {
            log.warn("[TemplatePromptAssembler] 模板引用不可用，按未使用模板处理 ref={}", templateRef);
        }
        return resolved;
    }

    /** 参考角色说明：只写序号与角色语义，不写 pictureId，也不写临时地址。 */
    private static String describeReferences(List<ReferenceBinding> bindings) {
        if (bindings.isEmpty()) {
            return null;
        }
        StringBuilder builder = new StringBuilder(REFERENCE_HEADER);
        for (int index = 0; index < bindings.size(); index++) {
            ReferenceBinding binding = bindings.get(index);
            String role = ReferenceBinding.normalizeRole(binding == null ? null : binding.role());
            if (role == null) {
                role = index == 0 ? ReferenceBinding.ROLE_SUBJECT : ReferenceBinding.ROLE_STYLE;
            }
            builder.append("\n- 第 ").append(index + 1).append(" 张：").append(role)
                    .append('（').append(roleMeaning(role)).append('）');
        }
        return builder.toString();
    }

    private static String roleMeaning(String role) {
        return switch (role) {
            case ReferenceBinding.ROLE_SUBJECT -> "主体参考，保持主体的外形、结构与关键特征";
            case ReferenceBinding.ROLE_STYLE -> "风格参考，对齐画风、色彩、光线与质感";
            case ReferenceBinding.ROLE_COLOR -> "色彩参考，对齐主色与配色关系";
            case ReferenceBinding.ROLE_COMPOSITION -> "构图参考，对齐布局与镜头关系";
            default -> "参考其视觉特征";
        };
    }

    /**
     * 一次合并结果。
     *
     * @param templateRef         规范模板引用；未使用模板时为 null
     * @param positive            最终正向文本，已按合并规则拼好，也是送审与送供应商的文本
     * @param negative            模板负向 prompt；可空
     * @param suggestedDimensions 模板建议尺寸；可空
     * @param bindings            归一化后的参考图绑定
     * @param templateApplied     是否真正用上了模板（解析失败时为 false）
     */
    public record AssembledPrompt(
            String templateRef,
            String positive,
            String negative,
            String suggestedDimensions,
            List<ReferenceBinding> bindings,
            boolean templateApplied
    ) {
        public AssembledPrompt {
            bindings = bindings == null ? List.of() : List.copyOf(bindings);
        }
    }
}
