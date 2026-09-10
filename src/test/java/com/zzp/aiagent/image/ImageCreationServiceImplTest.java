package com.zzp.aiagent.image;

import com.zzp.aiagent.conversation.TurnExecutionContext;
import com.zzp.aiagent.core.CoreContentSafetyClient;
import com.zzp.aiagent.core.CorePictureClient;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.chat.ChatRequest;
import com.zzp.aiagent.model.dto.chat.ReferenceBinding;
import com.zzp.aiagent.model.dto.image.ImageGenerationResult;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.service.ImageCreationService;
import com.zzp.aiagent.service.ImageCreationService.ImageCreationCommand;
import com.zzp.aiagent.service.ImageCreationService.ImageCreationResult;
import com.zzp.aiagent.service.PictureAiProfileService;
import com.zzp.aiagent.service.ReferenceImageProvider;
import com.zzp.aiagent.service.ReferenceImageProvider.ReferenceImageRequest;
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
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * <h3>测试目的</h3>
 * 验证 Stage G4.4 参考生图编排的退出门槛：越权/失效/数量/格式/BLOCK 一律在调用供应商之前拒绝、
 * feature flag 关闭时 fail-closed、额度拒绝不触达供应商、成功路径严格按
 * 授权→审核→预占→生成→保存 顺序执行，且幂等键复用 turn key。
 *
 * <h3>测试分类</h3>
 * 单元测试：全部依赖以 Mockito 替身注入，不发网络请求、不连数据库/Redis。
 */
@DisplayName("ImageCreationServiceImpl 参考生图编排")
class ImageCreationServiceImplTest {

    private static final String FOOTNOTE = "AI生成";
    private static final long PICTURE_A = 101L;
    private static final long PICTURE_B = 202L;
    private static final long SAVED_PICTURE_ID = 4242L;
    private static final String CONVERSATION_KEY = "user-7:conversation-9";

    private CorePictureClient pictures;
    private CoreContentSafetyClient safety;
    private ReferenceImageProvider provider;
    private UsageSecondaryActionService usage;
    private PictureAiProfileService profiles;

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

        referenceBytes = png(512, 512);
        generatedBytes = png(512, 512);
        turnId = UUID.randomUUID();

        TurnExecutionContext.set(new TurnExecutionContext(turnId, CONVERSATION_KEY));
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
    @DisplayName("非法 role 与非法 generationMethod 同样在授权之前拒绝")
    void invalidRoleAndMethodAreRejectedBeforeAuthorization() {
        ImageCreationCommand badRole = new ImageCreationCommand("画一张雪景", "1024x1024",
                List.of(PICTURE_A), List.of(new ReferenceBinding(PICTURE_A, "BACKGROUND")),
                ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), key(turnId));
        ImageCreationCommand textToImage = new ImageCreationCommand("画一张雪景", "1024x1024",
                List.of(PICTURE_A), List.of(), ChatRequest.GENERATION_METHOD_TEXT_TO_IMAGE,
                turnId.toString(), key(turnId));

        assertThatThrownBy(() -> service(true).create(badRole)).isInstanceOf(BusinessException.class);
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
        order.verify(safety).requireSafeText(eq("把这两张参考图合成一张雪景"), eq(turnId.toString()), anyString());
        order.verify(pictures).content(PICTURE_A);
        order.verify(pictures).content(PICTURE_B);
        order.verify(usage).execute(eq(UsageAction.REFERENCE_TO_IMAGE), any());
        order.verify(provider).generate(any());
        order.verify(pictures).upload(any(), eq("image/png"), anyString(), eq(true), anyString(), any());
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
        return new ImageCreationServiceImpl(pictures, safety, provider, usage, profiles, enabled, FOOTNOTE);
    }

    private ImageCreationCommand command(String prompt) {
        return new ImageCreationCommand(prompt, "1024x1024", List.of(PICTURE_A, PICTURE_B), List.of(),
                ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), key(turnId));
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
