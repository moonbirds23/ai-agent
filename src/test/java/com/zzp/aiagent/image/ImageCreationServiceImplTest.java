package com.zzp.aiagent.image;

import com.zzp.aiagent.conversation.TurnExecutionContext;
import com.zzp.aiagent.core.CoreContentSafetyClient;
import com.zzp.aiagent.core.CorePictureClient;
import com.zzp.aiagent.domain.template.StyleTemplateView;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.chat.ChatRequest;
import com.zzp.aiagent.model.dto.chat.ReferenceBinding;
import com.zzp.aiagent.model.dto.image.ImageGenerationResult;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.security.UserExecutionContext;
import com.zzp.aiagent.security.VerifiedIdentity;
import com.zzp.aiagent.service.ImageCreationService;
import com.zzp.aiagent.service.ImageCreationService.ImageCreationCommand;
import com.zzp.aiagent.service.ImageCreationService.ImageCreationResult;
import com.zzp.aiagent.service.PictureAiProfileService;
import com.zzp.aiagent.service.ReferenceImageProvider;
import com.zzp.aiagent.service.ReferenceImageProvider.ReferenceImageRequest;
import com.zzp.aiagent.service.StyleTemplateCatalog;
import com.zzp.aiagent.service.TemplatePromptAssembler;
import com.zzp.aiagent.service.impl.ImageCreationServiceImpl;
import com.zzp.aiagent.usage.UsageAction;
import com.zzp.aiagent.usage.UsageLimitException;
import com.zzp.aiagent.usage.UsageSecondaryActionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * <h3>测试目的</h3>
 * 验证 Stage G4.4/T4 参考生图编排的退出门槛：越权/失效/数量/格式/非 PASS 一律在调用供应商之前拒绝、
 * feature flag 关闭时 fail-closed、额度拒绝不触达供应商、成功路径严格按
 * 授权→合并+审核→下载归一化→预占→生成→强制永久保存 顺序执行，且幂等键复用 turn key。
 *
 * <p>审核与 prompt 合并使用<b>真实的</b> {@link TemplatePromptAssembler}，只把 core 审核客户端与
 * 模板目录替换为替身，因此「审核未 PASS 时供应商调用次数为 0」是在真实顺序上验证的。
 *
 * <h3>测试分类</h3>
 * 单元测试：全部依赖以 Mockito 替身注入，不发网络请求、不连数据库/Redis。
 */
@DisplayName("ImageCreationServiceImpl 参考生图编排")
class ImageCreationServiceImplTest {

    private static final String FOOTNOTE = "AI生成";
    private static final long USER_A = 7L;
    private static final long PICTURE_A = 101L;
    private static final long PICTURE_B = 202L;
    private static final long SAVED_PICTURE_ID = 4242L;
    private static final String CONVERSATION_KEY = "user-7:conversation-9";

    private CorePictureClient pictures;
    private CoreContentSafetyClient safety;
    private ReferenceImageProvider provider;
    private UsageSecondaryActionService usage;
    private PictureAiProfileService profiles;
    private StyleTemplateCatalog catalog;
    private TemplatePromptAssembler promptAssembler;

    private byte[] referenceBytes;
    private byte[] generatedBytes;
    private UUID turnId;

    @BeforeEach
    void setUp() throws IOException {
        pictures = mock(CorePictureClient.class);
        safety = mock(CoreContentSafetyClient.class);
        provider = mock(ReferenceImageProvider.class);
        usage = mock(UsageSecondaryActionService.class);
        profiles = mock(PictureAiProfileService.class);
        catalog = mock(StyleTemplateCatalog.class);
        // 默认没有可用模板：按「未使用模板」处理，绝不是「存在但无权」。
        when(catalog.resolve(anyLong(), nullable(String.class))).thenReturn(Optional.empty());
        promptAssembler = new TemplatePromptAssembler(catalog, safety);

        referenceBytes = png(512, 512);
        generatedBytes = png(512, 512);
        turnId = UUID.randomUUID();

        TurnExecutionContext.set(new TurnExecutionContext(turnId, CONVERSATION_KEY));
        UserExecutionContext.set(new VerifiedIdentity(USER_A, "token", () -> { }));
        when(pictures.authorize(any())).thenReturn(List.of(picture(PICTURE_A), picture(PICTURE_B)));
        when(pictures.content(any())).thenReturn(referenceBytes);
        when(pictures.upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any()))
                .thenReturn(picture(SAVED_PICTURE_ID));
        when(provider.generate(any())).thenReturn(generatedResult());
        // 二次预占放行时才允许真正调用供应商。
        doAnswer(invocation -> ((Callable<?>) invocation.getArgument(1)).call())
                .when(usage).execute(any(UsageAction.class), any());
    }

    @AfterEach
    void tearDown() {
        TurnExecutionContext.clear();
        UserExecutionContext.clear();
    }

    // ── G4.6 feature flag ─────────────────────────────────────────────

    @Test
    @DisplayName("feature flag 关闭：fail-closed 返回稳定错误，不触碰任何依赖")
    void featureFlagOffFailsClosedWithoutTouchingAnyDependency() {
        ImageCreationService service = service(false);

        assertThatThrownBy(() -> service.create(command("画一张雪景")))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> {
                    assertThat(((BusinessException) error).getCode())
                            .isEqualTo(ErrorCode.AI_MODEL_UNAVAILABLE.getCode());
                    assertThat(error.getMessage()).contains("参考生图未开放");
                });

        assertThat(service.isReferenceImageEnabled()).isFalse();
        verifyNoInteractions(pictures, safety, provider, usage, profiles);
    }

    @Test
    @DisplayName("feature flag 开启：可按显式参考图编排")
    void featureFlagOnEnablesTheOrchestration() {
        ImageCreationService service = service(true);

        assertThat(service.isReferenceImageEnabled()).isTrue();
        assertThat(service.create(command("画一张雪景")).pictureId()).isEqualTo(SAVED_PICTURE_ID);
    }

    // ── 调用前的输入关口 ───────────────────────────────────────────────

    @Test
    @DisplayName("bindings 与 ids 不一致：授权之前即拒绝")
    void bindingsMismatchIsRejectedBeforeAuthorization() {
        ImageCreationCommand mismatched = new ImageCreationCommand("画一张雪景", "1024x1024",
                List.of(PICTURE_A, PICTURE_B), List.of(new ReferenceBinding(PICTURE_A, "STYLE")),
                ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), key(turnId));

        assertThatThrownBy(() -> service(true).create(mismatched))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                        .isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));

        verifyNoInteractions(pictures, safety, provider, usage, profiles);
    }

    @Test
    @DisplayName("非法 role（含已下线的 COLOR/COMPOSITION）与非法 generationMethod 同样在授权之前拒绝")
    void invalidRoleAndMethodAreRejectedBeforeAuthorization() {
        ImageCreationCommand badRole = new ImageCreationCommand("画一张雪景", "1024x1024",
                List.of(PICTURE_A), List.of(new ReferenceBinding(PICTURE_A, "BACKGROUND")),
                ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), key(turnId));
        ImageCreationCommand retiredColor = new ImageCreationCommand("画一张雪景", "1024x1024",
                List.of(PICTURE_A), List.of(new ReferenceBinding(PICTURE_A, "COLOR")),
                ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), key(turnId));
        ImageCreationCommand textToImage = new ImageCreationCommand("画一张雪景", "1024x1024",
                List.of(PICTURE_A), List.of(), ChatRequest.GENERATION_METHOD_TEXT_TO_IMAGE,
                turnId.toString(), key(turnId));

        assertThatThrownBy(() -> service(true).create(badRole)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service(true).create(retiredColor)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service(true).create(textToImage)).isInstanceOf(BusinessException.class);

        verifyNoInteractions(pictures, safety, provider, usage, profiles);
    }

    @Test
    @DisplayName("多图授权终审：任一张无权整批失败，不下载、不审核、不调供应商")
    void unauthorizedReferenceFailsTheWholeBatchWithoutVendorCall() {
        // core 只返回其中一张的授权摘要 = 另一张无权/失效。
        when(pictures.authorize(any())).thenReturn(List.of(picture(PICTURE_A)));

        assertThatThrownBy(() -> service(true).create(command("画一张雪景")))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND.getCode()));

        verify(pictures, never()).content(any());
        verify(safety, never()).requireSafeText(any(), any(), any());
        verify(provider, never()).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        verify(usage, never()).execute(any(), any());
    }

    @Test
    @DisplayName("core 授权直接拒绝：原样 fail-closed，不向供应商发送任何图片")
    void authorizationRejectionFromCorePropagates() {
        when(pictures.authorize(any())).thenThrow(
                new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "参考图不存在或不可访问"));

        assertThatThrownBy(() -> service(true).create(command("画一张雪景")))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND.getCode()));

        verify(provider, never()).generate(any());
        verify(usage, never()).execute(any(), any());
    }

    @Test
    @DisplayName("prompt 被 BLOCK：拒绝且不下载参考图、不调供应商")
    void blockedPromptIsRejectedBeforeDownloadAndVendor() {
        doThrow(new BusinessException(ErrorCode.CONTENT_BLOCKED, "请求包含不支持的词汇"))
                .when(safety).requireSafeText(any(), any(), any());

        assertThatThrownBy(() -> service(true).create(command("画一张雪景")))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                        .isEqualTo(ErrorCode.CONTENT_BLOCKED.getCode()));

        verify(pictures, never()).content(any());
        verify(provider, never()).generate(any());
        verify(usage, never()).execute(any(), any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
    }

    @Test
    @DisplayName("参考图格式/尺寸非法：在额度预占与供应商调用之前终止")
    void invalidReferenceFormatIsRejectedBeforeQuotaAndVendor() {
        when(pictures.content(any())).thenReturn(new byte[] {1, 2, 3, 4, 5, 6});

        assertThatThrownBy(() -> service(true).create(command("画一张雪景")))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                        .isEqualTo(ErrorCode.IMAGE_FORMAT_INVALID.getCode()));

        verify(usage, never()).execute(any(), any());
        verify(provider, never()).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
    }

    // ── 额度关口 ──────────────────────────────────────────────────────

    @Test
    @DisplayName("额度拒绝：抛出稳定额度码且供应商从未被调用")
    void quotaRejectionNeverReachesTheProvider() {
        doThrow(new UsageLimitException(ErrorCode.QUOTA_EXCEEDED, "DISABLED", false, null, false,
                "该付费 AI 动作暂未获准"))
                .when(usage).execute(any(UsageAction.class), any());

        assertThatThrownBy(() -> service(true).create(command("画一张雪景")))
                .isInstanceOf(UsageLimitException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                        .isEqualTo(ErrorCode.QUOTA_EXCEEDED.getCode()));

        verify(provider, never()).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
    }

    @Test
    @DisplayName("同幂等键重放（该 turn 已执行）：不二次调用供应商、不产生第二张业务记录")
    void terminalReservationReplayIsRefusedBeforeTheProvider() {
        doThrow(new UsageLimitException(ErrorCode.CONFLICT_ERROR, "ACTION_ALREADY_TERMINAL", false, null, true,
                "本轮该付费动作已执行，请查询原 turn"))
                .when(usage).execute(any(UsageAction.class), any());

        assertThatThrownBy(() -> service(true).create(command("画一张雪景")))
                .isInstanceOf(UsageLimitException.class)
                .satisfies(error -> assertThat(((UsageLimitException) error).details().queryOriginalTurn())
                        .isTrue());

        verify(provider, never()).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
    }

    // ── 成功路径 ──────────────────────────────────────────────────────

    @Test
    @DisplayName("成功路径按 授权→审核→下载归一化→预占生成→保存 顺序执行并返回永久 pictureId")
    void successPathRunsTheGatesInOrderAndPersistsPermanently() {
        ImageCreationResult result = service(true).create(command("把这两张参考图合成一张雪景"));

        assertThat(result.pictureId()).isEqualTo(SAVED_PICTURE_ID);
        assertThat(result.referenceCount()).isEqualTo(2);
        assertThat(result.provider()).isEqualTo("TOKENHUB");
        assertThat(result.model()).isEqualTo("hy-image-v3");
        assertThat(result.mediaType()).isEqualTo("image/png");
        assertThat(result.references()).containsExactly(
                new ReferenceBinding(PICTURE_A, "SUBJECT"), new ReferenceBinding(PICTURE_B, "STYLE"));
        assertThat(result.metadata()).containsEntry("aiGenerated", true)
                .containsEntry("provider", "TOKENHUB")
                .containsEntry("model", "hy-image-v3")
                .containsEntry("referenceCount", 2)
                .containsEntry("referenceRoles", "SUBJECT,STYLE");
        assertThat(result.imageUrl()).isEqualTo("/api/v1/pictures/" + SAVED_PICTURE_ID + "/content");

        var order = inOrder(pictures, safety, provider, usage);
        order.verify(pictures).authorize(List.of(PICTURE_A, PICTURE_B));
        // 送审的是「用户 prompt + 参考角色说明」的合并文本（此处无模板），且发生在下载之前。
        order.verify(safety).requireSafeText(eq(mergedPrompt("把这两张参考图合成一张雪景", 2)),
                eq(turnId.toString()), eq("reference-image:" + key(turnId)));
        order.verify(pictures).content(PICTURE_A);
        order.verify(pictures).content(PICTURE_B);
        order.verify(usage).execute(eq(UsageAction.REFERENCE_TO_IMAGE), any());
        order.verify(provider).generate(any());
        order.verify(pictures).upload(any(), eq("image/png"), anyString(), eq(true), anyString(), any());
    }

    // ── T4：模板合并 + 审核顺序 ───────────────────────────────────────

    @Test
    @DisplayName("系统模板：模板段/用户需求段/参考图说明段一起送审，且整段合并文本就是送给供应商的 prompt")
    void systemTemplateIsMergedBeforeReviewAndSentToProvider() {
        when(catalog.resolve(USER_A, "system:oil-painting")).thenReturn(Optional.of(
                template("system:oil-painting", "油画质感", "厚涂油彩，明显笔触", "1024x1024")));

        service(true).create(commandWithTemplate("画一只猫", "system:oil-painting"));

        ArgumentCaptor<String> reviewed = ArgumentCaptor.forClass(String.class);
        verify(safety).requireSafeText(reviewed.capture(), eq(turnId.toString()),
                eq("reference-image:" + key(turnId)));
        assertThat(reviewed.getValue())
                .contains("风格模板【油画质感】：厚涂油彩，明显笔触")
                .contains("用户需求：画一只猫")
                .contains("参考图说明：")
                .contains("第 1 张：SUBJECT")
                .contains("第 2 张：STYLE")
                // 参考说明里绝不出现 pictureId（内部 ID 不进供应商请求）。
                .doesNotContain(String.valueOf(PICTURE_A))
                .doesNotContain(String.valueOf(PICTURE_B));

        ArgumentCaptor<ReferenceImageRequest> providerRequest = ArgumentCaptor.forClass(ReferenceImageRequest.class);
        verify(provider).generate(providerRequest.capture());
        assertThat(providerRequest.getValue().prompt()).isEqualTo(reviewed.getValue());

        ArgumentCaptor<Map<String, String>> provenance = ArgumentCaptor.forClass(Map.class);
        verify(pictures).upload(any(), anyString(), anyString(), eq(true), anyString(), provenance.capture());
        assertThat(provenance.getValue()).containsEntry("templateRef", "system:oil-painting");
    }

    @Test
    @DisplayName("个人模板：按 owner + user:<uuid> 解析，合并规则与系统模板完全一致")
    void personalTemplateIsMergedWithTheSameOwnerScopedRule() {
        String personalRef = "user:3f1e8e6e-1111-2222-3333-444444444444";
        when(catalog.resolve(USER_A, personalRef)).thenReturn(Optional.of(
                template(personalRef, "我的水墨", "留白，淡墨", null)));

        service(true).create(commandWithTemplate("画一只猫", personalRef));

        // 模板必须按当前用户（UserExecutionContext）解析，避免读到他人在个人模板。
        verify(catalog).resolve(USER_A, personalRef);
        ArgumentCaptor<String> reviewed = ArgumentCaptor.forClass(String.class);
        verify(safety).requireSafeText(reviewed.capture(), any(), any());
        assertThat(reviewed.getValue())
                .contains("风格模板【我的水墨】：留白，淡墨")
                .contains("用户需求：画一只猫")
                .contains("参考图说明：");

        ArgumentCaptor<ReferenceImageRequest> providerRequest = ArgumentCaptor.forClass(ReferenceImageRequest.class);
        verify(provider).generate(providerRequest.capture());
        assertThat(providerRequest.getValue().prompt()).isEqualTo(reviewed.getValue());

        ArgumentCaptor<Map<String, String>> provenance = ArgumentCaptor.forClass(Map.class);
        verify(pictures).upload(any(), anyString(), anyString(), eq(true), anyString(), provenance.capture());
        assertThat(provenance.getValue()).containsEntry("templateRef", personalRef);
    }

    @Test
    @DisplayName("模板不可解析（他人个人模板/已删除/停用/非法形状）：按无模板处理，仍生成成功且不暴露原因")
    void unresolvableTemplateFallsBackToUserPromptOnly() {
        // catalog 默认返回 empty：既不抛错，也不区分「不存在」与「无权」。
        ImageCreationResult result = service(true).create(commandWithTemplate("画一只猫", "user:3f1e8e6e-0000-0000-0000-000000000000"));

        assertThat(result.pictureId()).isEqualTo(SAVED_PICTURE_ID);
        ArgumentCaptor<String> reviewed = ArgumentCaptor.forClass(String.class);
        verify(safety).requireSafeText(reviewed.capture(), any(), any());
        assertThat(reviewed.getValue()).isEqualTo(mergedPrompt("画一只猫", 2));
    }

    @Test
    @DisplayName("非 PASS（REVIEW/审核不可用）：同样在下载/预占/供应商/保存之前终止")
    void nonPassReviewNeverReachesDownloadOrVendor() {
        for (ErrorCode code : List.of(ErrorCode.CONTENT_BLOCKED, ErrorCode.CONTENT_REVIEW_REQUIRED,
                ErrorCode.SAFETY_SERVICE_UNAVAILABLE)) {
            reset(safety);
            doThrow(new BusinessException(code, "审核未通过")).when(safety).requireSafeText(any(), any(), any());

            assertThatThrownBy(() -> service(true).create(command("画一张雪景")))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(error -> assertThat(((BusinessException) error).getCode()).isEqualTo(code.getCode()));

            verify(pictures, never()).content(any());
            verify(provider, never()).generate(any());
            verify(usage, never()).execute(any(), any());
            verify(usage, never()).execute(any(), any());
            verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        }
    }

    @Test
    @DisplayName("模板建议尺寸只在请求未指定尺寸时生效")
    void templateSuggestedDimensionsOnlyFillTheGap() {
        when(catalog.resolve(USER_A, "system:wide")).thenReturn(Optional.of(
                template("system:wide", "宽幅", "宽幅构图", "1536x1024")));

        service(true).create(new ImageCreationCommand("画一张雪景", null, List.of(PICTURE_A), List.of(),
                ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), key(turnId), "system:wide"));
        service(true).create(new ImageCreationCommand("画一张雪景", "1024x1024", List.of(PICTURE_A), List.of(),
                ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), key(turnId), "system:wide"));

        ArgumentCaptor<ReferenceImageRequest> providerRequest = ArgumentCaptor.forClass(ReferenceImageRequest.class);
        verify(provider, times(2)).generate(providerRequest.capture());
        assertThat(providerRequest.getAllValues()).extracting(ReferenceImageRequest::dimensions)
                .containsExactly("1536x1024", "1024x1024");
    }

    @Test
    @DisplayName("成功路径只把授权后的参考图字节交给供应商，且只传 2 张")
    void providerReceivesOnlyAuthorizedNormalizedReferences() {
        service(true).create(command("把这两张参考图合成一张雪景"));

        ArgumentCaptor<ReferenceImageRequest> captured = ArgumentCaptor.forClass(ReferenceImageRequest.class);
        verify(provider).generate(captured.capture());

        ReferenceImageRequest request = captured.getValue();
        assertThat(request.referenceCount()).isEqualTo(2);
        assertThat(request.references()).extracting(ReferenceImageProvider.ReferenceImageInput::pictureId)
                .containsExactly(PICTURE_A, PICTURE_B);
        assertThat(request.references()).extracting(ReferenceImageProvider.ReferenceImageInput::role)
                .containsExactly("SUBJECT", "STYLE");
        assertThat(request.footnote()).isEqualTo(FOOTNOTE);
        assertThat(request.references().get(0).bytes()).isEqualTo(referenceBytes);
    }

    @Test
    @DisplayName("幂等键复用 turn key：重放命中同一 core 幂等键，不产生第二张业务记录")
    void sameTurnReusesTheSameCoreIdempotencyKeyAndProvenance() {
        ImageCreationService service = service(true);
        service.create(command("把这两张参考图合成一张雪景"));
        service.create(command("把这两张参考图合成一张雪景"));

        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> provenance = ArgumentCaptor.forClass(Map.class);
        verify(pictures, times(2)).upload(any(), anyString(), anyString(), eq(true),
                keys.capture(), provenance.capture());

        assertThat(keys.getAllValues()).containsExactly(key(turnId), key(turnId));
        assertThat(keys.getValue()).isEqualTo("turn:" + turnId + ":generated");
        assertThat(provenance.getValue())
                .containsEntry("provider", "TOKENHUB")
                .containsEntry("model", "hy-image-v3")
                .containsEntry("turnId", turnId.toString())
                .containsEntry("conversationId", "conversation-9");
        // 供应商临时地址与 Base64 不进入返回值/元数据。
        ImageCreationResult result = service.create(command("把这两张参考图合成一张雪景"));
        assertThat(result.imageUrl()).doesNotContain("tokenhub").doesNotContain("http");
        assertThat(result.metadata()).doesNotContainKey("imageBase64");
    }

    @Test
    @DisplayName("结果缺少字节：拒绝保存并返回生成失败")
    void emptyGeneratedResultIsNotPersisted() {
        when(provider.generate(any())).thenReturn(
                new ImageGenerationResult(null, "  ", null, Map.of("provider", "tokenhub-hy-image-v3")));

        assertThatThrownBy(() -> service(true).create(command("画一张雪景")))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                        .isEqualTo(ErrorCode.IMAGE_GENERATION_FAILED.getCode()));

        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
    }

    // ── helpers ───────────────────────────────────────────────────────

    private ImageCreationService service(boolean enabled) {
        return new ImageCreationServiceImpl(pictures, provider, usage, profiles, promptAssembler, enabled, FOOTNOTE);
    }

    private ImageCreationCommand command(String prompt) {
        return new ImageCreationCommand(prompt, "1024x1024", List.of(PICTURE_A, PICTURE_B), List.of(),
                ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), key(turnId));
    }

    private ImageCreationCommand commandWithTemplate(String prompt, String templateRef) {
        return new ImageCreationCommand(prompt, "1024x1024", List.of(PICTURE_A, PICTURE_B), List.of(),
                ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), key(turnId), templateRef);
    }

    /** 与 TemplatePromptAssembler 同规则的期望文本，用来钉住「送审=送供应商」的同一段文本。 */
    private static String mergedPrompt(String userPrompt, int referenceCount) {
        StringBuilder builder = new StringBuilder(userPrompt).append("\n参考图说明：");
        for (int index = 0; index < referenceCount; index++) {
            builder.append("\n- 第 ").append(index + 1).append(" 张：")
                    .append(index == 0 ? "SUBJECT（主体参考，保持主体的外形、结构与关键特征）"
                            : "STYLE（风格参考，对齐画风、色彩、光线与质感）");
        }
        return builder.toString();
    }

    private static StyleTemplateView template(String ref, String name, String prompt, String dimensions) {
        return new StyleTemplateView(ref, name, prompt, null, dimensions,
                StyleTemplateView.Source.SYSTEM, true, false, null, null, ref, null, null, null);
    }

    private static String key(UUID turnId) {
        return "turn:" + turnId + ":generated";
    }

    private ImageGenerationResult generatedResult() {
        return new ImageGenerationResult(null,
                Base64.getEncoder().encodeToString(generatedBytes),
                null,
                Map.of("provider", "tokenhub-hy-image-v3", "model", "hy-image-v3", "mediaType", "image/png"));
    }

    private static GalleryPicture picture(long id) {
        return new GalleryPicture(id, "/api/v1/pictures/" + id + "/content", null, "参考图", null, null,
                List.of(), 1024L, 512, 512, 1.0, "png", 7L, null, 1, "#ffffff", "UPLOAD", false,
                null, null, "COS", null);
    }

    private static byte[] png(int width, int height) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }
}
