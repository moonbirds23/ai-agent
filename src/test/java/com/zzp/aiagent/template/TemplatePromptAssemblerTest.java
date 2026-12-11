package com.zzp.aiagent.template;

import com.zzp.aiagent.core.CoreContentSafetyClient;
import com.zzp.aiagent.domain.template.StyleTemplate;
import com.zzp.aiagent.domain.template.StyleTemplateProperties;
import com.zzp.aiagent.domain.template.TemplateInputPolicy;
import com.zzp.aiagent.domain.template.UserStyleTemplate;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.chat.ReferenceBinding;
import com.zzp.aiagent.service.StyleTemplateCatalog;
import com.zzp.aiagent.service.TemplatePromptAssembler;
import com.zzp.aiagent.service.UserStyleTemplateService;
import com.zzp.aiagent.service.impl.StyleTemplateServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * <h3>测试目的</h3>
 * 验证最终 prompt 合并组件：合并规则、文生图/参考生图共用同一组件，以及
 * 「core TMS 审核 PASS 之前，额度预占与供应商调用必须为 0」这条硬约束。
 *
 * <h3>测试分类</h3>
 * 纯单元测试。模板来源用真实 StyleTemplateServiceImpl（内存列表）+ 个人模板服务 mock；
 * core TMS 用 CoreContentSafetyClient mock 控制 PASS/BLOCK/REVIEW 三种决策。
 *
 * <h3>关键验证点</h3>
 * - 无模板时最终文本就是用户输入原文（保持历史行为，不引入回归）；
 * - 有模板时段落顺序固定：模板 -> 用户需求 -> 参考图说明；
 * - 参考图说明只出现序号与角色，不泄漏 pictureId；
 * - 停用/他人/非法引用按「没有模板」处理，不抛错、不给存在性信号；
 * - 生成前会对模板内容复检危险输入；
 * - BLOCK/REVIEW 时供应商与额度调用次数为 0；PASS 时先预占后调用。
 */
@DisplayName("TemplatePromptAssembler：最终 prompt 合并")
@Tag("unit")
class TemplatePromptAssemblerTest {

    private static final long ALICE = 7001L;
    private static final long BOB = 7002L;
    private static final String USER_PROMPT = "一只在雪地里的柴犬";

    private static final String SYSTEM_CODE = "ppt-business-flat";
    private static final String SYSTEM_NAME = "PPT 商务扁平插画";
    private static final String SYSTEM_PROMPT = "扁平矢量插画风格，干净背景";

    private CoreContentSafetyClient safety;
    private UserStyleTemplateService userTemplates;
    private TemplatePromptAssembler assembler;

    private GenerationPipeline pipeline;
    private UserStyleTemplate aliceTemplate;

    @BeforeEach
    void setUp() {
        List<StyleTemplate> system = List.of(new StyleTemplate(SYSTEM_CODE, SYSTEM_NAME, "work_study", "ppt",
                List.of("PPT"), SYSTEM_PROMPT, "避免写实", "16:9"));
        StyleTemplateProperties properties = new StyleTemplateProperties();
        properties.setStyles(system);

        Instant now = Instant.now();
        aliceTemplate = new UserStyleTemplate(UUID.randomUUID(), ALICE, "我的电影感",
                "电影感光影，细腻层次", "低清晰度，文字水印", "1344x768", true, now, now, null);

        userTemplates = mock(UserStyleTemplateService.class);
        when(userTemplates.findEnabled(eq(ALICE), eq(aliceTemplate.id()))).thenReturn(Optional.of(aliceTemplate));
        when(userTemplates.findEnabled(eq(BOB), any())).thenReturn(Optional.empty());

        safety = mock(CoreContentSafetyClient.class);
        StyleTemplateCatalog catalog = new StyleTemplateCatalog(new StyleTemplateServiceImpl(properties), userTemplates);
        assembler = new TemplatePromptAssembler(catalog, safety);
        pipeline = new GenerationPipeline(assembler);
    }

    private static List<ReferenceBinding> bindings(Long... pictureIds) {
        List<ReferenceBinding> result = new java.util.ArrayList<>();
        for (int index = 0; index < pictureIds.length; index++) {
            result.add(new ReferenceBinding(pictureIds[index],
                    index == 0 ? ReferenceBinding.ROLE_SUBJECT : ReferenceBinding.ROLE_STYLE));
        }
        return result;
    }

    private static void assertCode(Throwable thrown, ErrorCode expected) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getCode()).isEqualTo(expected.getCode());
    }

    @Nested
    @DisplayName("合并规则")
    class Merge {

        @Test
        @DisplayName("不使用模板时最终文本就是用户输入原文（文生图历史行为不变）")
        void withoutTemplateKeepsUserPrompt() {
            TemplatePromptAssembler.AssembledPrompt assembled =
                    assembler.assemble(ALICE, null, "  " + USER_PROMPT + "  ", List.of());

            assertThat(assembled.positive()).isEqualTo(USER_PROMPT);
            assertThat(assembled.templateApplied()).isFalse();
            assertThat(assembled.templateRef()).isNull();
            assertThat(assembled.negative()).isNull();
            assertThat(assembled.suggestedDimensions()).isNull();
        }

        @Test
        @DisplayName("系统模板：模板段在前、用户需求段在后")
        void mergesSystemTemplateThenUserPrompt() {
            TemplatePromptAssembler.AssembledPrompt assembled =
                    assembler.assemble(ALICE, SYSTEM_CODE, USER_PROMPT, List.of());

            assertThat(assembled.positive()).isEqualTo(
                    "风格模板【" + SYSTEM_NAME + "】：" + SYSTEM_PROMPT + "\n用户需求：" + USER_PROMPT);
            assertThat(assembled.templateRef()).isEqualTo("system:" + SYSTEM_CODE);
            assertThat(assembled.negative()).isEqualTo("避免写实");
            assertThat(assembled.suggestedDimensions()).isEqualTo("16:9");
            assertThat(assembled.templateApplied()).isTrue();
        }

        @Test
        @DisplayName("旧的裸系统 code 与带前缀写法产生同一段文本")
        void legacyBareCodeBehavesLikePrefixedRef() {
            String legacy = assembler.assemble(ALICE, SYSTEM_CODE, USER_PROMPT, List.of()).positive();
            String prefixed = assembler.assemble(ALICE, "system:" + SYSTEM_CODE, USER_PROMPT, List.of()).positive();

            assertThat(legacy).isEqualTo(prefixed);
        }

        @Test
        @DisplayName("个人模板带上自己的负向 prompt 与建议尺寸")
        void mergesUserTemplate() {
            TemplatePromptAssembler.AssembledPrompt assembled =
                    assembler.assemble(ALICE, aliceTemplate.ref(), USER_PROMPT, List.of());

            assertThat(assembled.positive()).isEqualTo(
                    "风格模板【我的电影感】：电影感光影，细腻层次\n用户需求：" + USER_PROMPT);
            assertThat(assembled.templateRef()).isEqualTo("user:" + aliceTemplate.id());
            assertThat(assembled.negative()).isEqualTo("低清晰度，文字水印");
            assertThat(assembled.suggestedDimensions()).isEqualTo("1344x768");
        }

        @Test
        @DisplayName("参考生图追加参考图说明，只写序号与角色，不泄漏 pictureId")
        void appendsReferenceRolesWithoutIds() {
            List<ReferenceBinding> bindings = bindings(4242L, 5353L);

            TemplatePromptAssembler.AssembledPrompt assembled =
                    assembler.assemble(ALICE, SYSTEM_CODE, USER_PROMPT, bindings);

            assertThat(assembled.positive()).contains("参考图说明：");
            assertThat(assembled.positive()).contains("第 1 张：SUBJECT").contains("第 2 张：STYLE");
            assertThat(assembled.positive()).doesNotContain("4242").doesNotContain("5353");
            assertThat(assembled.bindings()).hasSize(2);
        }

        @Test
        @DisplayName("停用/他人/非法引用按未使用模板处理，不抛错")
        void unresolvedRefFallsBackToNoTemplate() {
            UUID disabled = UUID.randomUUID();
            when(userTemplates.findEnabled(eq(ALICE), eq(disabled))).thenReturn(Optional.empty());

            assertThat(assembler.assemble(ALICE, "user:" + disabled, USER_PROMPT, List.of()).templateApplied())
                    .isFalse();
            assertThat(assembler.assemble(ALICE, "user:not-a-uuid", USER_PROMPT, List.of()).positive())
                    .isEqualTo(USER_PROMPT);
            assertThat(assembler.assemble(BOB, aliceTemplate.ref(), USER_PROMPT, List.of()).positive())
                    .isEqualTo(USER_PROMPT);
            assertThat(assembler.assemble(ALICE, "system:not-exist", USER_PROMPT, List.of()).positive())
                    .isEqualTo(USER_PROMPT);
        }

        @Test
        @DisplayName("没有任何内容时拒绝空 prompt")
        void rejectsEmptyMergedPrompt() {
            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> assembler.assemble(ALICE, null, "   ", List.of())), ErrorCode.PARAMS_ERROR);
        }

        @Test
        @DisplayName("合并结果超过长度上限时拒绝")
        void rejectsOverlongMergedPrompt() {
            String tooLong = "x".repeat(TemplatePromptAssembler.MAX_MERGED_LENGTH + 1);

            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> assembler.assemble(ALICE, null, tooLong, List.of())), ErrorCode.PARAMS_ERROR);
        }

        @Test
        @DisplayName("生成前复检模板内容：策略收紧前写入的危险模板同样被拒绝")
        void revalidatesStoredTemplateContent() {
            UserStyleTemplate dangerous = new UserStyleTemplate(UUID.randomUUID(), ALICE, "危险模板",
                    "正常内容 {{inject}}", null, null, true, Instant.now(), Instant.now(), null);
            when(userTemplates.findEnabled(eq(ALICE), eq(dangerous.id()))).thenReturn(Optional.of(dangerous));

            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> assembler.assemble(ALICE, dangerous.ref(), USER_PROMPT, List.of())),
                    ErrorCode.PARAMS_ERROR);
        }

        @Test
        @DisplayName("允许的尺寸枚举由输入策略统一暴露")
        void exposesSupportedDimensions() {
            assertThat(TemplateInputPolicy.sortedDimensions())
                    .containsExactly("1024x1024", "1344x768", "768x1344");
        }
    }

    @Nested
    @DisplayName("文生图 / 参考生图共用同一合并组件")
    class SharedAssembly {

        @Test
        @DisplayName("相同输入下两条链路的合并前缀完全一致")
        void bothChannelsShareTheMergedText() {
            TemplatePromptAssembler.AssembledPrompt textToImage =
                    assembler.assemble(ALICE, aliceTemplate.ref(), USER_PROMPT, List.of());
            TemplatePromptAssembler.AssembledPrompt referenceToImage =
                    assembler.assemble(ALICE, aliceTemplate.ref(), USER_PROMPT, bindings(4242L));

            String sharedPrefix = "风格模板【我的电影感】：电影感光影，细腻层次\n用户需求：" + USER_PROMPT;
            assertThat(textToImage.positive()).isEqualTo(sharedPrefix);
            assertThat(referenceToImage.positive()).startsWith(sharedPrefix);
            assertThat(referenceToImage.positive()).isEqualTo(sharedPrefix + "\n参考图说明：\n- 第 1 张：SUBJECT（主体参考，保持主体的外形、结构与关键特征）");
        }

        @Test
        @DisplayName("两条链路都经过同一个审核入口，审核文本就是合并文本")
        void bothChannelsReviewTheSameText() {
            pipeline.generateWithTemplate(USER_PROMPT, aliceTemplate.ref(), List.of());
            pipeline.generateWithTemplate(USER_PROMPT, aliceTemplate.ref(), bindings(4242L));

            verify(safety, org.mockito.Mockito.times(2))
                    .requireSafeText(anyString(), eq("turn-1"), eq("key-1"));
        }
    }

    @Nested
    @DisplayName("审核门禁：PASS 之前供应商与额度调用必须为 0")
    class ReviewGate {

        @Test
        @DisplayName("BLOCK：抛 CONTENT_BLOCKED，供应商 0 次、额度 0 次")
        void blockStopsBeforeProvider() {
            doThrow(new BusinessException(ErrorCode.CONTENT_BLOCKED))
                    .when(safety).requireSafeText(any(), any(), any());

            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> pipeline.generate(USER_PROMPT, aliceTemplate.ref(), List.of())),
                    ErrorCode.CONTENT_BLOCKED);

            verifyNoInteractions(pipeline.provider);
            verifyNoInteractions(pipeline.reserve);
        }

        @Test
        @DisplayName("REVIEW：同样在供应商之前终止")
        void reviewStopsBeforeProvider() {
            doThrow(new BusinessException(ErrorCode.CONTENT_REVIEW_REQUIRED))
                    .when(safety).requireSafeText(any(), any(), any());

            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> pipeline.generate(USER_PROMPT, aliceTemplate.ref(), bindings(4242L))),
                    ErrorCode.CONTENT_REVIEW_REQUIRED);

            verifyNoInteractions(pipeline.provider);
            verifyNoInteractions(pipeline.reserve);
        }

        @Test
        @DisplayName("审核服务不可用时同样不调用供应商")
        void safetyUnavailableStopsBeforeProvider() {
            doThrow(new BusinessException(ErrorCode.SAFETY_SERVICE_UNAVAILABLE))
                    .when(safety).requireSafeText(any(), any(), any());

            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> pipeline.generate(USER_PROMPT, null, List.of())),
                    ErrorCode.SAFETY_SERVICE_UNAVAILABLE);

            verifyNoInteractions(pipeline.provider);
        }

        @Test
        @DisplayName("PASS：先预占额度再调用供应商，且供应商收到的是合并后的文本")
        void passReservesThenCallsProvider() {
            String result = pipeline.generate(USER_PROMPT, aliceTemplate.ref(), bindings(4242L));

            InOrder order = inOrder(pipeline.reserve, pipeline.provider);
            order.verify(pipeline.reserve).run();
            order.verify(pipeline.provider).generate(anyString());
            verify(pipeline.provider, never()).generate(USER_PROMPT);
            verify(pipeline.provider).generate(
                    "风格模板【我的电影感】：电影感光影，细腻层次\n用户需求：" + USER_PROMPT
                            + "\n参考图说明：\n- 第 1 张：SUBJECT（主体参考，保持主体的外形、结构与关键特征）");
            assertThat(result).isEqualTo("generated");
        }

        @Test
        @DisplayName("缺少幂等键时拒绝，避免审核无法幂等")
        void requiresIdempotencyKey() {
            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> assembler.assembleAndReview(ALICE, null, USER_PROMPT, List.of(), "turn-1", " ")),
                    ErrorCode.PARAMS_ERROR);
            verifyNoInteractions(safety);
        }
    }

    /** 测试用最小生图链路：额度预占 + 供应商调用都放在「审核之后」的回调里。 */
    private static final class GenerationPipeline {

        interface ImageProvider {
            String generate(String prompt);
        }

        private final TemplatePromptAssembler assembler;
        private final Runnable reserve = mock(Runnable.class);
        private final ImageProvider provider = mock(ImageProvider.class);

        GenerationPipeline(TemplatePromptAssembler assembler) {
            this.assembler = assembler;
            when(provider.generate(anyString())).thenReturn("generated");
        }

        /** 文生图路径：不带参考图。 */
        String generate(String userPrompt, String templateRef, List<ReferenceBinding> bindings) {
            return generateWithTemplate(userPrompt, templateRef, bindings);
        }

        /** 文生图与参考生图共用：只有 bindings 不同。 */
        String generateWithTemplate(String userPrompt, String templateRef, List<ReferenceBinding> bindings) {
            return assembler.assembleReviewThenExecute(ALICE, templateRef, userPrompt, bindings,
                    "turn-1", "key-1", assembled -> {
                        reserve.run();
                        return provider.generate(assembled.positive());
                    });
        }
    }
}
