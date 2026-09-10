package com.zzp.aiagent.image;

import com.zzp.aiagent.agent.AgentResult;
import com.zzp.aiagent.agent.AgentState;
import com.zzp.aiagent.agent.WorkflowEngine;
import com.zzp.aiagent.agent.executor.AgentExecutor;
import com.zzp.aiagent.agent.prompt.PromptBudgetManager;
import com.zzp.aiagent.agent.prompt.PromptProperties;
import com.zzp.aiagent.agent.task.RecoveryPolicy;
import com.zzp.aiagent.agent.task.TaskLedger;
import com.zzp.aiagent.agent.task.TaskPlan;
import com.zzp.aiagent.agent.task.TaskPromptBuilder;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.memory.MemoryContextBuilder;
import com.zzp.aiagent.memory.MemoryWriter;
import com.zzp.aiagent.model.dto.chat.ChatRequest;
import com.zzp.aiagent.model.dto.chat.ReferenceBinding;
import com.zzp.aiagent.model.vo.ChatResponseVO;
import com.zzp.aiagent.observability.AgentObservabilityProperties;
import com.zzp.aiagent.observability.AgentTelemetry;
import com.zzp.aiagent.service.ChatMediaService;
import com.zzp.aiagent.service.ConversationLimitService;
import com.zzp.aiagent.service.GalleryService;
import com.zzp.aiagent.service.ImageCreationService;
import com.zzp.aiagent.service.ImageCreationService.ImageCreationCommand;
import com.zzp.aiagent.service.ImageCreationService.ImageCreationResult;
import com.zzp.aiagent.service.PictureAiProfileService;
import com.zzp.aiagent.service.RagService;
import com.zzp.aiagent.service.impl.ChatServiceImpl;
import com.zzp.aiagent.service.impl.PromptReferenceAssembler;
import com.zzp.aiagent.tool.CurrentImageContext;
import com.zzp.aiagent.tool.ToolProgressContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.tck.TestObservationRegistry;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <h3>测试目的</h3>
 * 验证 ChatServiceImpl 的最小参考生图路由：只有「显式要求参考生图」才走 G4.4 编排；
 * feature flag 关闭、无参考图或显式 TEXT_TO_IMAGE 时既有 agent/文生图链路完全不变（可回滚）。
 *
 * <h3>测试分类</h3>
 * 单元测试：Agent 编排与参考生图编排均为 Mockito 替身。
 */
@DisplayName("ChatServiceImpl 参考生图最小路由")
class ReferenceImageRoutingTest {

    private static final String CHAT_ID = "chat-routing-1";
    private static final String MESSAGE = "按我选的参考图生成一张雪景";
    private static final long REFERENCE_ID = 9L;
    private static final long SAVED_PICTURE_ID = 8801L;

    private WorkflowEngine workflowEngine;
    private TaskLedger ledger;
    private ImageCreationService imageCreationService;
    private ChatServiceImpl chatService;

    @BeforeEach
    void setUp() {
        GalleryService galleryService = mock(GalleryService.class);
        PictureAiProfileService profileService = mock(PictureAiProfileService.class);
        ChatMediaService mediaService = mock(ChatMediaService.class);
        ConversationLimitService limitService = mock(ConversationLimitService.class);
        MemoryContextBuilder memoryContextBuilder = mock(MemoryContextBuilder.class);
        MemoryWriter memoryWriter = mock(MemoryWriter.class);
        RagService ragService = mock(RagService.class);
        PromptReferenceAssembler promptReferenceAssembler = mock(PromptReferenceAssembler.class);
        AgentExecutor executor = mock(AgentExecutor.class);
        workflowEngine = mock(WorkflowEngine.class);
        ledger = new TaskLedger();
        imageCreationService = mock(ImageCreationService.class);

        when(workflowEngine.plan(any(ChatRequest.class), anyString(), anyString())).thenAnswer(invocation -> {
            TaskPlan plan = TaskPlan.chat(invocation.getArgument(2), invocation.<ChatRequest>getArgument(0).message());
            ledger.startPlan(plan);
            return plan;
        });
        when(workflowEngine.selectExecutor(any(TaskPlan.class))).thenReturn(executor);
        when(workflowEngine.isManualExecution(any(TaskPlan.class))).thenReturn(false);
        when(workflowEngine.execute(any(), any(TaskPlan.class)))
                .thenReturn(new AgentResult(AgentState.FINISHED, "已生成图片。", null));
        when(memoryContextBuilder.build(anyString())).thenReturn(List.of());
        when(executor.execute(any())).thenReturn(new AgentResult(AgentState.FINISHED, "已生成图片。", null));

        AgentTelemetry telemetry = new AgentTelemetry(TestObservationRegistry.create(),
                new SimpleMeterRegistry(),
                new StaticListableBeanFactory().getBeanProvider(Tracer.class),
                new AgentObservabilityProperties(true, false));

        chatService = new ChatServiceImpl(galleryService, profileService, mediaService, limitService,
                new CurrentImageContext(), new ToolProgressContext(), ledger, new RecoveryPolicy(),
                workflowEngine, memoryContextBuilder, memoryWriter, new TaskPromptBuilder(),
                new PromptBudgetManager(new PromptProperties(1500, 1200, 2500, 2500)), ragService,
                promptReferenceAssembler, telemetry, imageCreationService);
    }

    @Test
    @DisplayName("feature flag 关闭：请求继续走既有 agent 链路（G4 前行为完整回滚）")
    void disabledFlagKeepsTheLegacyAgentPath() {
        when(imageCreationService.isReferenceImageEnabled()).thenReturn(false);

        ChatResponseVO response = chatService.chat(referenceRequest(ChatRequest.GENERATION_METHOD_AUTO), CHAT_ID);

        assertThat(response.type()).isEqualTo("chat");
        verify(workflowEngine).execute(any(), any(TaskPlan.class));
        verify(imageCreationService, never()).create(any());
    }

    @Test
    @DisplayName("feature flag 开启 + mode=image_generation + 参考图：走 G4.4 编排并返回 image_generated")
    void enabledFlagRoutesReferenceGenerationToTheOrchestrator() {
        when(imageCreationService.isReferenceImageEnabled()).thenReturn(true);
        when(imageCreationService.create(any())).thenReturn(result());

        ChatResponseVO response = chatService.chat(referenceRequest(ChatRequest.GENERATION_METHOD_AUTO), CHAT_ID);

        assertThat(response.type()).isEqualTo("image_generated");
        assertThat(response.pictureId()).isEqualTo(SAVED_PICTURE_ID);
        assertThat(response.savedToGallery()).isTrue();
        assertThat(response.imageUrl()).isEqualTo("/api/v1/pictures/" + SAVED_PICTURE_ID + "/content");

        ArgumentCaptor<ImageCreationCommand> command = ArgumentCaptor.forClass(ImageCreationCommand.class);
        verify(imageCreationService).create(command.capture());
        assertThat(command.getValue().prompt()).isEqualTo(MESSAGE);
        assertThat(command.getValue().dimensions()).isEqualTo("1024x1024");
        assertThat(command.getValue().referencePictureIds()).containsExactly(REFERENCE_ID);
        assertThat(command.getValue().turnId()).isNotBlank();
        assertThat(command.getValue().idempotencyKey())
                .isEqualTo("turn:" + command.getValue().turnId() + ":generated");
        // 编排完全绕过 agent/工具链路，文生图逻辑不受影响。
        verify(workflowEngine, never()).plan(any(), anyString(), anyString());
        verify(workflowEngine, never()).execute(any(), any(TaskPlan.class));
    }

    @Test
    @DisplayName("feature flag 开启但没有参考图：仍走既有文生图链路")
    void enabledFlagWithoutReferencesKeepsTheLegacyPath() {
        when(imageCreationService.isReferenceImageEnabled()).thenReturn(true);

        ChatResponseVO response = chatService.chat(new ChatRequest(MESSAGE, null, null, null, null,
                ChatRequest.MODE_IMAGE_GENERATION, List.of(), null, null, null, null), CHAT_ID);

        assertThat(response.type()).isEqualTo("chat");
        verify(workflowEngine).execute(any(), any(TaskPlan.class));
        verify(imageCreationService, never()).create(any());
    }

    @Test
    @DisplayName("显式 generationMethod=TEXT_TO_IMAGE 带参考图：不进入参考生图编排")
    void explicitTextToImageNeverEntersTheReferenceOrchestration() {
        when(imageCreationService.isReferenceImageEnabled()).thenReturn(true);

        ChatResponseVO response = chatService.chat(
                referenceRequest(ChatRequest.GENERATION_METHOD_TEXT_TO_IMAGE), CHAT_ID);

        assertThat(response.type()).isEqualTo("chat");
        verify(workflowEngine).execute(any(), any(TaskPlan.class));
        verify(imageCreationService, never()).create(any());
    }

    @Test
    @DisplayName("编排失败（BLOCK/额度/越权）：原样向上抛出，不静默降级为文生图")
    void orchestrationFailurePropagatesInsteadOfFallingBack() {
        when(imageCreationService.isReferenceImageEnabled()).thenReturn(true);
        when(imageCreationService.create(any()))
                .thenThrow(new BusinessException(ErrorCode.CONTENT_BLOCKED, "请求包含不支持的词汇"));

        assertThatThrownBy(() -> chatService.chat(referenceRequest(ChatRequest.GENERATION_METHOD_AUTO), CHAT_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode())
                        .isEqualTo(ErrorCode.CONTENT_BLOCKED.getCode()));

        verify(workflowEngine, never()).execute(any(), any(TaskPlan.class));
    }

    private static ChatRequest referenceRequest(String generationMethod) {
        return new ChatRequest(MESSAGE, null, null, null, null, ChatRequest.MODE_IMAGE_GENERATION,
                List.of(REFERENCE_ID), null, null, null, null,
                List.of(new ReferenceBinding(REFERENCE_ID, "SUBJECT")), generationMethod);
    }

    private static ImageCreationResult result() {
        return new ImageCreationResult(SAVED_PICTURE_ID,
                "/api/v1/pictures/" + SAVED_PICTURE_ID + "/content", "image/png", "TOKENHUB", "hy-image-v3", 1,
                List.of(new ReferenceBinding(REFERENCE_ID, "SUBJECT")), Map.of("aiGenerated", true));
    }
}
