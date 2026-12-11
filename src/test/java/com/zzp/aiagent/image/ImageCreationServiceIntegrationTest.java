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
import com.zzp.aiagent.usage.UsageProperties;
import com.zzp.aiagent.usage.UsageReservation;
import com.zzp.aiagent.usage.UsageReservationService;
import com.zzp.aiagent.usage.UsageSecondaryActionService;
import com.zzp.aiagent.usage.admission.AdmissionDecision;
import com.zzp.aiagent.usage.admission.AdmissionLease;
import com.zzp.aiagent.usage.admission.UsageAdmissionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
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
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * <h3>测试目的</h3>
 * G4.7「跨用户/超时/重放/费用/保存失败集成测试」。与
 * {@code ImageCreationServiceImplTest}（纯单元替身）不同，本类装配<b>真实的</b>
 * {@link ImageCreationServiceImpl} + {@link UsageSecondaryActionService}，只把外部边界
 * （{@link CorePictureClient}、{@link CoreContentSafetyClient}、{@link ReferenceImageProvider}、
 * {@code UsageReservationService}/{@code UsageAdmissionService} 的持久化与准入）替换为 Mockito 替身。
 * 这样「越权整批失败」「额度关口不可绕过」「超时不得退费」「供应商成功后保存失败的计费语义」
 * 是在真实编排顺序 + 真实二次预占状态机上验证的，而不是在替身上假设出来的。
 *
 * <h3>与 G4 退出门槛的对应</h3>
 * <ul>
 *   <li>退出门槛「1~3 张图片逐张 core 终审；越权、失效、数量/格式异常在调用前拒绝」→ 命题 1、2；</li>
 *   <li>退出门槛「结果先审核再保存」→ 命题 3；</li>
 *   <li>验证矩阵「多参考授权：A 同时引用自己的图和 B 的私有图 → 整批失败且不向供应商发送图片」→ 命题 1；</li>
 *   <li>验证矩阵「幂等费用一致：同 key 并发、断流、超时、重启 → 最多一次供应商执行和一次结算」→ 命题 5、6；</li>
 *   <li>稳定错误语义「不得把审核拒绝、额度不足和供应商故障统一映射成系统错误」→ 命题 3、4、5；</li>
 *   <li>退出门槛「关闭 feature flag 可完整回滚」→ 命题 8。</li>
 * </ul>
 *
 * <h3>测试分类</h3>
 * 集成测试（进程内、L1）：不连真库、不连真供应商、不发网络请求；真实组件为编排服务与二次预占服务。
 */
@DisplayName("G4.7 参考生图集成：越权/参数/审核/额度/超时/重放/保存失败")
class ImageCreationServiceIntegrationTest {

    private static final long USER_A = 7L;
    private static final long MINE = 101L;
    private static final long MINE_2 = 102L;
    /** 属于用户 B 的私图：A 无权引用。 */
    private static final long FOREIGN_PRIVATE = 202L;
    private static final long SAVED_PICTURE_ID = 4242L;
    private static final long RESERVATION_ID = 8801L;
    private static final String FOOTNOTE = "AI生成";
    private static final String CONVERSATION_KEY = "user-7:conversation-9";
    private static final UUID CONVERSATION_ID = UUID.fromString("00000000-0000-0000-0000-000000000009");
    private static final String PROMPT = "把这两张参考图合成一张雪景";

    private CorePictureClient pictures;
    private CoreContentSafetyClient safety;
    private ReferenceImageProvider provider;
    private PictureAiProfileService profiles;
    private UsageReservationService reservations;
    private UsageAdmissionService admission;

    /** 真实二次预占服务：G4.7 的计费/超时/重放命题由它产生真实状态迁移。 */
    private UsageSecondaryActionService usage;
    private UsageReservation reservation;
    private ImageCreationService service;
    /** 真实的合并+审核组件：审核客户端与模板目录为替身，保证「非 PASS 不触达下载/预占/供应商」。 */
    private TemplatePromptAssembler promptAssembler;

    private byte[] referenceBytes;
    private byte[] generatedBytes;
    private UUID turnId;

    @BeforeEach
    void setUp() throws IOException {
        pictures = mock(CorePictureClient.class);
        safety = mock(CoreContentSafetyClient.class);
        provider = mock(ReferenceImageProvider.class);
        profiles = mock(PictureAiProfileService.class);
        reservations = mock(UsageReservationService.class);
        admission = mock(UsageAdmissionService.class);

        UsageProperties properties = new UsageProperties();
        UsageProperties.Policy policy = new UsageProperties.Policy();
        policy.setProvider("tokenhub");
        policy.setModel("hy-image-v3");
        policy.setReservedUnits(1);
        policy.setReservedCostMicros(120_000);
        properties.getActions().put(UsageAction.REFERENCE_TO_IMAGE, policy);
        usage = new UsageSecondaryActionService(reservations, admission, properties);

        StyleTemplateCatalog catalog = mock(StyleTemplateCatalog.class);
        when(catalog.resolve(anyLong(), nullable(String.class))).thenReturn(Optional.empty());
        promptAssembler = new TemplatePromptAssembler(catalog, safety);

        turnId = UUID.randomUUID();
        TurnExecutionContext.set(new TurnExecutionContext(turnId, CONVERSATION_KEY));
        UserExecutionContext.set(new VerifiedIdentity(USER_A, "token", () -> { }));

        referenceBytes = png(512, 512);
        generatedBytes = png(512, 512);

        reservation = new UsageReservation(RESERVATION_ID, USER_A, CONVERSATION_ID, turnId,
                "turn:" + turnId + ":request", UsageAction.REFERENCE_TO_IMAGE, 1, 120_000,
                "tokenhub", "hy-image-v3", "NOT_SENT", "RESERVED", true);

        when(reservations.findByTurnAction(any(), any())).thenReturn(Optional.empty());
        when(admission.acquireNested(any())).thenReturn(allowedLease());
        when(reservations.reserveForTurn(any(), any())).thenReturn(reservation);

        when(pictures.authorize(any())).thenReturn(List.of(picture(MINE), picture(MINE_2), picture(FOREIGN_PRIVATE)));
        when(pictures.content(any())).thenReturn(referenceBytes);
        when(pictures.upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any()))
                .thenReturn(picture(SAVED_PICTURE_ID));
        when(provider.generate(any())).thenReturn(generatedResult());

        service = service(true);
    }

    @AfterEach
    void tearDown() {
        TurnExecutionContext.clear();
        UserExecutionContext.clear();
    }

    // ── 命题 1：跨用户越权整批失败 ────────────────────────────────────

    @Test
    @DisplayName("命题1 越权：A 引用 B 的私图 → core 终审缺 id → 整批失败，不下载任何一张、不调供应商、不保存")
    void foreignPrivateReferenceFailsWholeBatchBeforeDownloadOrVendor() {
        // core 只对 A 自己的两张授权：B 的私图整批否决。
        when(pictures.authorize(any())).thenReturn(List.of(picture(MINE_2), picture(MINE)));

        BusinessException failure = assertRejected(
                () -> service.create(command(List.of(MINE, FOREIGN_PRIVATE, MINE_2), List.of())),
                ErrorCode.RESOURCE_NOT_FOUND);

        assertThat(failure.getMessage()).contains("参考图不存在或不可访问");
        // 终审请求必须携带全部请求 id（含越权那张），由 core 决定，平台不做本地猜测。
        verify(pictures).authorize(List.of(MINE, FOREIGN_PRIVATE, MINE_2));
        // 不部分成功后继续：连 A 自己的参考图字节也不下载，B 的私图字节更不会流出。
        verify(pictures, never()).content(any());
        verify(safety, never()).requireSafeText(any(), any(), any());
        verify(provider, never()).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        verifyNoInteractions(profiles);
        assertNoReservationOrAdmission();
    }

    @Test
    @DisplayName("命题1 越权（2 张其中 1 张越权）→ 失败批次不把 B 的 id 带进上传或供应商入参，不部分成功")
    void twoReferenceBatchWithOneForeignIdIsRejectedWithoutPartialSend() {
        when(pictures.authorize(any())).thenReturn(List.of(picture(MINE)));

        assertRejected(() -> service.create(command(List.of(MINE, FOREIGN_PRIVATE), List.of())),
                ErrorCode.RESOURCE_NOT_FOUND);

        verify(pictures).authorize(List.of(MINE, FOREIGN_PRIVATE));
        verify(pictures, never()).content(any());
        verify(provider, never()).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        verifyNoInteractions(profiles);
        assertNoReservationOrAdmission();
    }

    @Test
    @DisplayName("命题1 core 直接拒绝整批授权 → 原样 fail-closed，无下载、无供应商、无记录")
    void coreBatchAuthorizeRejectionPropagatesWithoutAnySideEffect() {
        when(pictures.authorize(any())).thenThrow(
                new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "参考图不存在或不可访问"));

        assertRejected(() -> service.create(command(List.of(MINE, FOREIGN_PRIVATE), List.of())),
                ErrorCode.RESOURCE_NOT_FOUND);

        verify(pictures, never()).content(any());
        verify(safety, never()).requireSafeText(any(), any(), any());
        verify(provider, never()).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        assertNoReservationOrAdmission();
    }

    // ── 命题 2：数量/格式/role 非法在调用供应商之前拒绝 ─────────────────

    @Test
    @DisplayName("命题2 0 张参考图 → PARAMS_ERROR，且不触碰授权/审核/额度/供应商任何依赖")
    void zeroReferencesAreRejectedBeforeAnyDependency() {
        BusinessException failure = assertRejected(() -> service.create(command(List.of(), List.of())),
                ErrorCode.PARAMS_ERROR);
        assertThat(failure.getMessage()).contains("1~" + ReferenceBinding.MAX_REFERENCES);

        assertNothingAtAllWasTouched();
    }

    @Test
    @DisplayName("命题2 4 张参考图 → PARAMS_ERROR（超过冻结上限），调用供应商前拒绝")
    void fourReferencesAreRejectedBeforeAnyDependency() {
        BusinessException failure = assertRejected(
                () -> service.create(command(List.of(MINE, MINE_2, FOREIGN_PRIVATE, 999L), List.of())),
                ErrorCode.PARAMS_ERROR);
        assertThat(failure.getMessage()).contains("不超过 " + ReferenceBinding.MAX_REFERENCES);

        assertNothingAtAllWasTouched();
    }

    @Test
    @DisplayName("命题2 重复 id/非正 id/非法 role/id 与 bindings 不一致 → 全部在授权与供应商之前 PARAMS_ERROR")
    void shapeViolationsAreRejectedBeforeAuthorizationAndVendor() {
        record InvalidCase(String label, ImageCreationCommand command) { }

        List<InvalidCase> cases = List.of(
                new InvalidCase("重复 id", command(List.of(MINE, MINE), List.of())),
                new InvalidCase("非正 id", command(List.of(0L), List.of())),
                new InvalidCase("非法 role", new ImageCreationCommand(PROMPT, "1024x1024", List.of(MINE),
                        List.of(new ReferenceBinding(MINE, "BACKGROUND")),
                        ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), coreKey())),
                new InvalidCase("ids 为空却提交 bindings", new ImageCreationCommand(PROMPT, "1024x1024", List.of(),
                        List.of(new ReferenceBinding(MINE, "SUBJECT")),
                        ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), coreKey())),
                new InvalidCase("bindings 数量与 ids 不一致", new ImageCreationCommand(PROMPT, "1024x1024",
                        List.of(MINE), List.of(new ReferenceBinding(MINE, "SUBJECT"),
                        new ReferenceBinding(MINE_2, "STYLE")),
                        ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), coreKey())),
                new InvalidCase("bindings 含未声明的 id", new ImageCreationCommand(PROMPT, "1024x1024",
                        List.of(MINE, MINE_2), List.of(new ReferenceBinding(MINE, "SUBJECT"),
                        new ReferenceBinding(FOREIGN_PRIVATE, "STYLE")),
                        ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), coreKey())),
                new InvalidCase("bindings 自身重复 id", new ImageCreationCommand(PROMPT, "1024x1024",
                        List.of(MINE, MINE_2), List.of(new ReferenceBinding(MINE, "SUBJECT"),
                        new ReferenceBinding(MINE, "STYLE")),
                        ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), coreKey())),
                new InvalidCase("负数 id", command(List.of(-1L), List.of())),
                new InvalidCase("role 不在冻结白名单内", new ImageCreationCommand(PROMPT, "1024x1024",
                        List.of(MINE), List.of(new ReferenceBinding(MINE, "MASK")),
                        ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), coreKey())),
                new InvalidCase("TEXT_TO_IMAGE 走错编排", new ImageCreationCommand(PROMPT, "1024x1024",
                        List.of(MINE), List.of(), ChatRequest.GENERATION_METHOD_TEXT_TO_IMAGE,
                        turnId.toString(), coreKey())),
                new InvalidCase("prompt 为空白", new ImageCreationCommand("   ", "1024x1024",
                        List.of(MINE), List.of(), ChatRequest.GENERATION_METHOD_AUTO,
                        turnId.toString(), coreKey())),
                new InvalidCase("幂等键为空", new ImageCreationCommand(PROMPT, "1024x1024",
                        List.of(MINE), List.of(), ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), "  ")));

        for (InvalidCase invalid : cases) {
            assertThatThrownBy(() -> service.create(invalid.command()))
                    .as("非法输入应在调用供应商前被拒绝: %s", invalid.label())
                    .isInstanceOf(BusinessException.class)
                    .satisfies(error -> assertThat(((BusinessException) error).getCode())
                            .as("错误码必须稳定可区分: %s", invalid.label())
                            .isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));
        }

        assertNothingAtAllWasTouched();
    }

    @Test
    @DisplayName("命题2 role 空白/缺省不是非法：按默认 SUBJECT 归一化后继续编排（避免误杀）")
    void blankRoleDefaultsInsteadOfBeingRejected() {
        ImageCreationResult result = service.create(new ImageCreationCommand(PROMPT, "1024x1024",
                List.of(MINE), List.of(new ReferenceBinding(MINE, "   ")),
                ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), coreKey()));

        assertThat(result.pictureId()).isEqualTo(SAVED_PICTURE_ID);
        assertThat(result.references()).containsExactly(new ReferenceBinding(MINE, "SUBJECT"));

        ArgumentCaptor<ReferenceImageRequest> request = ArgumentCaptor.forClass(ReferenceImageRequest.class);
        verify(provider).generate(request.capture());
        assertThat(request.getValue().references())
                .extracting(ReferenceImageProvider.ReferenceImageInput::role)
                .containsExactly("SUBJECT");
    }

    @Test
    @DisplayName("命题2 空 bindings 元素在构造命令时即被拒绝（List.copyOf fail-fast，运行期不可达）")
    void nullBindingElementCannotEvenBeConstructed() {
        assertThatThrownBy(() -> new ImageCreationCommand(PROMPT, "1024x1024", List.of(MINE),
                java.util.Arrays.asList((ReferenceBinding) null),
                ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), coreKey()))
                .isInstanceOf(NullPointerException.class);
    }

    // ── 命题 3：文本审核 BLOCK 在下载/预占/供应商之前 ───────────────────

    @Test
    @DisplayName("命题3 prompt 命中 BLOCK → 不下载参考图、不预占额度、不调供应商、不保存")
    void blockedPromptIsRejectedBeforeDownloadReservationAndVendor() {
        doThrow(new BusinessException(ErrorCode.CONTENT_BLOCKED, "请求包含不支持的词汇"))
                .when(safety).requireSafeText(any(), any(), any());

        BusinessException failure = assertRejected(() -> service.create(command()), ErrorCode.CONTENT_BLOCKED);
        assertThat(failure.getMessage()).contains("不支持的词汇");

        // 审核发生在授权之后、下载之前，且带上了 turn 与幂等键作为 subjectRef；
        // 送审文本是「用户 prompt + 参考角色说明」的合并结果（T4 起由 TemplatePromptAssembler 生成）。
        verify(pictures).authorize(List.of(MINE, MINE_2));
        verify(safety).requireSafeText(argThat(text -> text.startsWith(PROMPT)
                        && text.contains("参考图说明：") && text.contains("第 1 张：SUBJECT")),
                eq(turnId.toString()), eq("reference-image:" + coreKey()));
        verify(pictures, never()).content(any());
        verify(provider, never()).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        assertNoReservationOrAdmission();
    }

    @Test
    @DisplayName("命题3 审核 REVIEW/服务不可用同样在调用供应商前 fail-closed（无静默降级）")
    void reviewAndSafetyOutageAreAlsoFailClosedBeforeVendor() {
        doThrow(new BusinessException(ErrorCode.CONTENT_REVIEW_REQUIRED))
                .when(safety).requireSafeText(any(), any(), any());
        assertRejected(() -> service.create(command()), ErrorCode.CONTENT_REVIEW_REQUIRED);

        doThrow(new BusinessException(ErrorCode.SAFETY_SERVICE_UNAVAILABLE))
                .when(safety).requireSafeText(any(), any(), any());
        assertRejected(() -> service.create(command()), ErrorCode.SAFETY_SERVICE_UNAVAILABLE);

        verify(pictures, never()).content(any());
        verify(provider, never()).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        assertNoReservationOrAdmission();
    }

    // ── 命题 4：额度拒绝不触达供应商 ───────────────────────────────────

    @Test
    @DisplayName("命题4 准入拒绝 QUOTA_EXCEEDED → proceed() 不执行、供应商零调用、不留下预占行")
    void quotaExceededNeverExecutesTheProviderCall() {
        when(admission.acquireNested(any())).thenReturn(
                new AdmissionLease(AdmissionDecision.DISABLED, "lease", 0, 0, null, null, null));

        assertRejected(() -> service.create(command()), ErrorCode.QUOTA_EXCEEDED);

        verify(provider, never()).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        // 被拒即不建预占行：不存在需要回收的孤儿 reservation。
        verify(reservations, never()).reserveForTurn(any(), any());
        verify(reservations, never()).markAccepted(any());
        verify(reservations, never()).settle(any(), any(), any(), any(), anyBoolean());
        verify(reservations, never()).release(any(), anyString());
        verify(reservations, never()).markUnknown(any(), anyString());
    }

    @Test
    @DisplayName("命题4 准入依赖不可用 DEPENDENCY_UNAVAILABLE → 稳定错误码，供应商零调用")
    void dependencyUnavailableNeverExecutesTheProviderCall() {
        when(admission.acquireNested(any())).thenReturn(
                new AdmissionLease(AdmissionDecision.DEPENDENCY_UNAVAILABLE, "lease", 0, 0, null, null, null));

        assertRejected(() -> service.create(command()), ErrorCode.DEPENDENCY_UNAVAILABLE);

        verify(provider, never()).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        verify(reservations, never()).reserveForTurn(any(), any());
        verify(reservations, never()).release(any(), anyString());
    }

    @Test
    @DisplayName("命题4 预占写入本身失败 → 供应商零调用，且准入租约被释放（不泄漏并发额度）")
    void reservationFailureNeverExecutesTheProviderCallAndReleasesTheLease() {
        when(reservations.reserveForTurn(any(), any())).thenThrow(new UsageLimitException(
                ErrorCode.QUOTA_EXCEEDED, "DAILY_REFERENCE_TO_IMAGE", false, null, false, "当日 AI 额度已用尽"));

        assertRejected(() -> service.create(command()), ErrorCode.QUOTA_EXCEEDED);

        verify(provider, never()).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        verify(admission).release(any());
        verify(reservations, never()).markAccepted(any());
        verify(reservations, never()).settle(any(), any(), any(), any(), anyBoolean());
    }

    // ── 命题 5：provider 超时/断连不得自动重发、不得退费 ────────────────

    @Test
    @DisplayName("命题5 provider 抛超时（RESULT_UNKNOWN）→ 预占转 UNKNOWN 不退费、不重发、不产生第二张记录")
    void providerTimeoutBecomesUnknownAndIsNeverResentOrRefunded() {
        when(provider.generate(any())).thenThrow(new BusinessException(
                ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN, "TokenHub 请求超时，生成结果不确定"));

        assertRejected(() -> service.create(command()), ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN);

        // 最多一次供应商执行：没有自动重发。
        verify(provider, times(1)).generate(any());
        // 无法证明供应商是否已计费 → 置 UNKNOWN，绝不 RELEASE（费用不被抹除）。
        verify(reservations).markAccepted(reservation);
        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(reservations).markUnknown(eq(reservation), reason.capture());
        // 注意：TokenHub adapter 把超时扁平化为不带 cause 的 BusinessException(RESULT_UNKNOWN)，
        // 因此 UsageSecondaryActionService.isTimeout 探测不到 TimeoutException，落到 OUTCOME_UNPROVEN。
        // 终态同样是 UNKNOWN/EXPIRED_REVIEW（费用不退），只有审计原因码精度下降。
        assertThat(reason.getValue()).isEqualTo("SECONDARY_PROVIDER_OUTCOME_UNPROVEN");
        verify(reservations, never()).markSucceeded(reservation);
        verify(reservations, never()).markFailed(reservation);
        verify(reservations, never()).settle(any(), any(), any(), any(), anyBoolean());
        verify(reservations, never()).release(any(), anyString());
        // 供应商没有成功结果 → 不保存任何业务记录。
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        verify(admission).release(any());
    }

    @Test
    @DisplayName("命题5 带 TimeoutException 根因的失败 → 以 SECONDARY_PROVIDER_RESULT_UNKNOWN 记账且不退费")
    void timeoutRootCauseIsRecordedAsProviderResultUnknown() {
        when(provider.generate(any())).thenThrow(new CompletionException(new TimeoutException("read timed out")));

        Throwable thrown = catchThrowable(() -> service.create(command()));
        assertThat(thrown).isInstanceOf(CompletionException.class);

        verify(provider, times(1)).generate(any());
        verify(reservations).markUnknown(reservation, "SECONDARY_PROVIDER_RESULT_UNKNOWN");
        verify(reservations, never()).release(any(), anyString());
        verify(reservations, never()).settle(any(), any(), any(), any(), anyBoolean());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
    }

    @Test
    @DisplayName("命题5 超时后再重放同一 turn → 终态拒绝，供应商仍只执行过一次、不产生第二张记录")
    void replayAfterUnknownOutcomeIsRefusedWithoutSecondVendorExecution() {
        when(provider.generate(any())).thenThrow(new BusinessException(
                ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN, "TokenHub 服务异常，生成结果不确定"));
        assertRejected(() -> service.create(command()), ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN);

        // 预占已进入 UNKNOWN/EXPIRED_REVIEW 终态。
        when(reservations.findByTurnAction(turnId, UsageAction.REFERENCE_TO_IMAGE)).thenReturn(Optional.of(
                new UsageReservation(RESERVATION_ID, USER_A, CONVERSATION_ID, turnId, "turn:" + turnId + ":request",
                        UsageAction.REFERENCE_TO_IMAGE, 1, 120_000, "tokenhub", "hy-image-v3",
                        "UNKNOWN", "EXPIRED_REVIEW", true)));

        UsageLimitException replay = assertUsageConflict(() -> service.create(command()));

        assertThat(replay.details().queryOriginalTurn()).isTrue();
        assertThat(replay.details().limitType()).isEqualTo("ACTION_ALREADY_TERMINAL");
        verify(provider, times(1)).generate(any());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        verify(reservations, times(1)).markUnknown(eq(reservation), anyString());
    }

    // ── 命题 6：同幂等键重放只发生一次供应商执行与一次结算 ───────────────

    @Test
    @DisplayName("命题6 同 turn/key 重放：真实关口拒绝，供应商只执行一次、只结算一次、只落一张记录")
    void settledTurnReplayIsRefusedWithoutSecondVendorExecutionOrSettlement() {
        ImageCreationResult first = service.create(command());
        assertThat(first.pictureId()).isEqualTo(SAVED_PICTURE_ID);

        // 第一轮结算后的终态。
        when(reservations.findByTurnAction(turnId, UsageAction.REFERENCE_TO_IMAGE)).thenReturn(Optional.of(
                new UsageReservation(RESERVATION_ID, USER_A, CONVERSATION_ID, turnId, "turn:" + turnId + ":request",
                        UsageAction.REFERENCE_TO_IMAGE, 1, 120_000, "tokenhub", "hy-image-v3",
                        "SUCCEEDED", "SETTLED", true)));

        UsageLimitException replay = assertUsageConflict(() -> service.create(command()));
        assertThat(replay.details().queryOriginalTurn()).isTrue();

        verify(provider, times(1)).generate(any());
        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(pictures, times(1)).upload(any(), anyString(), anyString(), eq(true), keys.capture(), any());
        assertThat(keys.getValue()).isEqualTo(coreKey());
        verify(reservations, times(1)).markSucceeded(reservation);
        verify(reservations, times(1)).settle(reservation, null, null, null, true);
        verify(reservations, never()).markUnknown(any(), anyString());
        verify(reservations, never()).release(any(), anyString());
        verify(admission, times(1)).acquireNested(any());
    }

    @Test
    @DisplayName("命题6 重放必须复用同一 core 幂等键：绕过本地关口时 core 仍按同 key 去重为同一 pictureId")
    void repeatedSaveReusesTheSameCoreIdempotencyKeyAndPictureId() {
        // 这一变体刻意让二次预占放行两次，模拟「关口被绕过/并发竞态」时 core 侧的去重兜底。
        UsageSecondaryActionService permissiveUsage = mock(UsageSecondaryActionService.class);
        when(permissiveUsage.execute(any(), any())).thenAnswer(invocation ->
                ((java.util.concurrent.Callable<?>) invocation.getArgument(1)).call());
        ImageCreationService bypassed = new ImageCreationServiceImpl(
                pictures, provider, permissiveUsage, profiles, promptAssembler, true, FOOTNOTE);

        ImageCreationResult first = bypassed.create(command());
        ImageCreationResult second = bypassed.create(command());

        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(pictures, times(2)).upload(any(), anyString(), anyString(), eq(true), keys.capture(), any());
        assertThat(keys.getAllValues()).containsExactly(coreKey(), coreKey());
        // core 按同一幂等键去重 → 返回同一张业务记录，不产生第二张图片。
        assertThat(second.pictureId()).isEqualTo(first.pictureId()).isEqualTo(SAVED_PICTURE_ID);
        assertThat(second.referenceCount()).isEqualTo(first.referenceCount());
        verify(provider, times(2)).generate(any());
    }

    // ── 命题 7：供应商已发生的费用不因保存失败而被抹除 ───────────────────

    @Test
    @DisplayName("命题7 供应商成功后 upload 失败 → 已发生费用仍被结算、不退费、不留孤儿预占、不重发供应商")
    void saveFailureAfterVendorSuccessKeepsIncurredCostAndLeavesNoOrphanReservation() {
        when(pictures.upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any()))
                .thenThrow(new BusinessException(ErrorCode.IMAGE_GENERATION_FAILED, "参考生图保存失败"));

        assertRejected(() -> service.create(command()), ErrorCode.IMAGE_GENERATION_FAILED);

        // 供应商调用已经发生 → 必须完成状态推进与结算，费用留在账本上。
        verify(reservations).markAccepted(reservation);
        verify(reservations).markSucceeded(reservation);
        verify(reservations).settle(reservation, null, null, null, true);
        // 绝不因为保存失败而把已发生的供应商费用退掉或改成未证明状态。
        verify(reservations, never()).release(any(), anyString());
        verify(reservations, never()).markUnknown(any(), anyString());
        verify(reservations, never()).markFailed(any());
        // 不重发供应商、不产生第二张业务记录，也不触发画像索引。
        verify(provider, times(1)).generate(any());
        verify(pictures, times(1)).upload(any(), anyString(), anyString(), eq(true), eq(coreKey()), any());
        verifyNoInteractions(profiles);
        verify(admission).release(any());
    }

    @Test
    @DisplayName("命题7 core 返回 200 但无 pictureId → 同样按保存失败处理，费用已结算且无孤儿预占")
    void coreSaveWithoutPictureIdAlsoRetainsTheIncurredCost() {
        when(pictures.upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any()))
                .thenReturn(picture(null));

        assertRejected(() -> service.create(command()), ErrorCode.IMAGE_GENERATION_FAILED);

        verify(reservations).markSucceeded(reservation);
        verify(reservations).settle(reservation, null, null, null, true);
        verify(reservations, never()).release(any(), anyString());
        verify(reservations, never()).markUnknown(any(), anyString());
        verify(provider, times(1)).generate(any());
        verifyNoInteractions(profiles);
    }

    @Test
    @DisplayName("命题7 供应商结果无法解码 → 保存阶段失败但费用已结算，未调用 core 保存")
    void undecodableVendorResultFailsAfterBillingWithoutPersisting() {
        when(provider.generate(any())).thenReturn(new ImageGenerationResult(null, "!!not-base64!!", null,
                Map.of("provider", "tokenhub-hy-image-v3", "mediaType", "image/png")));

        assertRejected(() -> service.create(command()), ErrorCode.IMAGE_GENERATION_FAILED);

        verify(reservations).markSucceeded(reservation);
        verify(reservations).settle(reservation, null, null, null, true);
        verify(reservations, never()).release(any(), anyString());
        verify(reservations, never()).markUnknown(any(), anyString());
        verify(pictures, never()).upload(any(), anyString(), anyString(), anyBoolean(), anyString(), any());
        verify(provider, times(1)).generate(any());
    }

    // ── 命题 8：feature flag 关闭时 fail-closed ────────────────────────

    @Test
    @DisplayName("命题8 REFERENCE_IMAGE_FEATURE_ENABLED=false → fail-closed，不触碰任何依赖（含额度与审核）")
    void featureFlagOffFailsClosedWithoutTouchingAnyDependency() {
        ImageCreationService disabled = service(false);

        assertRejected(() -> disabled.create(command()), ErrorCode.AI_MODEL_UNAVAILABLE);
        assertThat(disabled.isReferenceImageEnabled()).isFalse();

        verifyNoInteractions(pictures, safety, provider, profiles);
        assertNoReservationOrAdmission();
    }

    @Test
    @DisplayName("命题8 flag 关闭优先于一切入参校验：非法/空请求也绝不触达依赖，不静默降级为文生图")
    void featureFlagOffShortCircuitsEveryOtherGate() {
        ImageCreationService disabled = service(false);

        List<ImageCreationCommand> requests = List.of(
                command(),
                command(List.of(), List.of()),
                command(List.of(MINE, MINE_2, FOREIGN_PRIVATE, 999L), List.of()),
                new ImageCreationCommand(PROMPT, "1024x1024", List.of(MINE), List.of(),
                        ChatRequest.GENERATION_METHOD_TEXT_TO_IMAGE, turnId.toString(), coreKey()));

        for (ImageCreationCommand request : requests) {
            assertRejected(() -> disabled.create(request), ErrorCode.AI_MODEL_UNAVAILABLE);
        }

        verifyNoInteractions(pictures, safety, provider, profiles);
        assertNoReservationOrAdmission();
    }

    // ── helpers ───────────────────────────────────────────────────────

    private ImageCreationService service(boolean enabled) {
        return new ImageCreationServiceImpl(pictures, provider, usage, profiles, promptAssembler, enabled, FOOTNOTE);
    }

    private ImageCreationCommand command() {
        return command(List.of(MINE, MINE_2), List.of());
    }

    private ImageCreationCommand command(List<Long> referenceIds, List<ReferenceBinding> bindings) {
        return new ImageCreationCommand(PROMPT, "1024x1024", referenceIds, bindings,
                ChatRequest.GENERATION_METHOD_AUTO, turnId.toString(), coreKey());
    }

    private String coreKey() {
        return "turn:" + turnId + ":generated";
    }

    private static BusinessException assertRejected(ThrowingCallable call, ErrorCode expected) {
        Throwable thrown = catchThrowable(call);
        assertThat(thrown).isInstanceOf(BusinessException.class);
        BusinessException failure = (BusinessException) thrown;
        assertThat(failure.getCode()).isEqualTo(expected.getCode());
        return failure;
    }

    /** 重放同一 turn 的付费动作时必须拿到 CONFLICT_ERROR + queryOriginalTurn。 */
    private static UsageLimitException assertUsageConflict(ThrowingCallable call) {
        Throwable thrown = catchThrowable(call);
        assertThat(thrown).isInstanceOf(UsageLimitException.class);
        UsageLimitException failure = (UsageLimitException) thrown;
        assertThat(failure.getCode()).isEqualTo(ErrorCode.CONFLICT_ERROR.getCode());
        return failure;
    }

    /** 参数/审核/越权关口失败时，不得产生任何额度预占或并发租约。 */
    private void assertNoReservationOrAdmission() {
        verify(reservations, never()).findByTurnAction(any(), any());
        verify(reservations, never()).reserveForTurn(any(), any());
        verify(reservations, never()).markAccepted(any());
        verify(reservations, never()).markSucceeded(any());
        verify(reservations, never()).markFailed(any());
        verify(reservations, never()).markUnknown(any(), anyString());
        verify(reservations, never()).settle(any(), any(), any(), any(), anyBoolean());
        verify(reservations, never()).release(any(), anyString());
        verify(admission, never()).acquire(any());
    }

    /** flag 关闭或入参非法：连外部边界都不应被读到。 */
    private void assertNothingAtAllWasTouched() {
        verifyNoInteractions(pictures, safety, provider, profiles);
        assertNoReservationOrAdmission();
    }

    private static AdmissionLease allowedLease() {
        return new AdmissionLease(AdmissionDecision.ALLOWED, "lease",
                System.currentTimeMillis() + 1000, 0, "u", "p", "m");
    }

    private ImageGenerationResult generatedResult() {
        return new ImageGenerationResult(null,
                Base64.getEncoder().encodeToString(generatedBytes),
                null,
                Map.of("provider", "tokenhub-hy-image-v3", "model", "hy-image-v3", "mediaType", "image/png"));
    }

    private static GalleryPicture picture(Long id) {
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
