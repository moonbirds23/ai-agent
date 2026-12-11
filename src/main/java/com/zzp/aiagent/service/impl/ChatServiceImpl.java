package com.zzp.aiagent.service.impl;

import com.zzp.aiagent.agent.AgentResult;
import com.zzp.aiagent.agent.AgentState;
import com.zzp.aiagent.agent.WorkflowEngine;
import com.zzp.aiagent.agent.executor.AgentExecutor;
import com.zzp.aiagent.agent.executor.AgentInput;
import com.zzp.aiagent.agent.prompt.PromptBudgetManager;
import com.zzp.aiagent.agent.task.RecoveryPolicy;
import com.zzp.aiagent.agent.task.ResponseComposer;
import com.zzp.aiagent.agent.task.StepStatus;
import com.zzp.aiagent.agent.task.TaskLedger;
import com.zzp.aiagent.agent.task.TaskPlan;
import com.zzp.aiagent.agent.task.TaskPromptBuilder;
import com.zzp.aiagent.agent.task.TaskType;
import com.zzp.aiagent.agent.task.ToolExecutionRecord;
import com.zzp.aiagent.agent.task.VerificationResult;
import com.zzp.aiagent.common.ThrowUtils;
import com.zzp.aiagent.domain.gallery.GalleryImportUrlRequest;
import com.zzp.aiagent.domain.gallery.GalleryUploadRequest;
import com.zzp.aiagent.domain.rag.RagContext;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.chat.ChatRequest;
import com.zzp.aiagent.model.dto.image.ImageGenerationResult;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.model.entity.PictureAiProfile;
import com.zzp.aiagent.model.enums.StorageLocation;
import com.zzp.aiagent.model.vo.ChatResponseVO;
import com.zzp.aiagent.model.vo.ImageGeneratedEventVO;
import com.zzp.aiagent.model.vo.StreamEventVO;
import com.zzp.aiagent.memory.MemoryContextBuilder;
import com.zzp.aiagent.memory.MemoryWriter;
import com.zzp.aiagent.observability.AgentObservationKeys;
import com.zzp.aiagent.observability.AgentObservationNames;
import com.zzp.aiagent.observability.AgentTelemetry;
import com.zzp.aiagent.service.ChatMediaService;
import com.zzp.aiagent.service.ChatService;
import com.zzp.aiagent.service.ConversationLimitService;
import com.zzp.aiagent.service.GalleryService;
import com.zzp.aiagent.service.ImageCreationService;
import com.zzp.aiagent.service.PictureAiProfileService;
import com.zzp.aiagent.service.RagService;
import com.zzp.aiagent.tool.CurrentImageContext;
import com.zzp.aiagent.tool.ToolProgressContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.content.Media;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import io.micrometer.observation.Observation;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.core.publisher.SignalType;

import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Chat service — orchestration role.
 * <p>
 * Responsibilities:
 * <ul>
 *   <li>Pre-processing: image auto-save, media construction, reference context.</li>
 *   <li>Delegate execution to the selected AgentExecutor.</li>
 *   <li>Post-processing: hallucination guard, VO construction.</li>
 * </ul>
 * Advisor chain (managed by Agent):
 * ContentGuard(0) → AgentTrace(5) → MCMA(built-in) → Logging(30) → ExceptionGuard(MAX)
 */
@Service
@Profile("!test")
@Slf4j
public class ChatServiceImpl implements ChatService {

    private static final long MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    private static final Set<String> ALLOWED_IMAGE_TYPES = Set.of("png", "jpeg", "jpg", "webp", "gif");
    private static final Pattern PSEUDO_SEARCH_GALLERY =
            Pattern.compile("^\\s*searchGallery\\([\"“](.*?)[\"”]\\)\\s*$");

    private final GalleryService galleryService;
    private final PictureAiProfileService pictureAiProfileService;
    private final ChatMediaService chatMediaService;
    private final ConversationLimitService conversationLimitService;
    private final CurrentImageContext currentImageContext;
    private final ToolProgressContext toolProgressContext;
    private final TaskLedger taskLedger;
    private final RecoveryPolicy recoveryPolicy;
    private final WorkflowEngine workflowEngine;
    private final MemoryContextBuilder memoryContextBuilder;
    private final MemoryWriter memoryWriter;
    private final TaskPromptBuilder taskPromptBuilder;
    private final PromptBudgetManager promptBudgetManager;
    private final RagService ragService;
    private final PromptReferenceAssembler promptReferenceAssembler;
    private final AgentTelemetry telemetry;
    /** G4.4 显式参考生图编排；为 null 时参考生图路由不生效（既有链路不受影响）。 */
    private final ImageCreationService imageCreationService;

    @org.springframework.beans.factory.annotation.Autowired
    public ChatServiceImpl(GalleryService galleryService,
                           PictureAiProfileService pictureAiProfileService,
                           ChatMediaService chatMediaService,
                           ConversationLimitService conversationLimitService,
                           CurrentImageContext currentImageContext,
                           ToolProgressContext toolProgressContext,
                           TaskLedger taskLedger,
                           RecoveryPolicy recoveryPolicy,
                           WorkflowEngine workflowEngine,
                           MemoryContextBuilder memoryContextBuilder,
                           MemoryWriter memoryWriter,
                           TaskPromptBuilder taskPromptBuilder,
                           PromptBudgetManager promptBudgetManager,
                           RagService ragService,
                           PromptReferenceAssembler promptReferenceAssembler,
                           AgentTelemetry telemetry,
                           ImageCreationService imageCreationService) {
        this.galleryService = galleryService;
        this.pictureAiProfileService = pictureAiProfileService;
        this.chatMediaService = chatMediaService;
        this.conversationLimitService = conversationLimitService;
        this.currentImageContext = currentImageContext;
        this.toolProgressContext = toolProgressContext;
        this.taskLedger = taskLedger;
        this.recoveryPolicy = recoveryPolicy;
        this.workflowEngine = workflowEngine;
        this.memoryContextBuilder = memoryContextBuilder;
        this.memoryWriter = memoryWriter;
        this.taskPromptBuilder = taskPromptBuilder;
        this.promptBudgetManager = promptBudgetManager;
        this.ragService = ragService;
        this.promptReferenceAssembler = promptReferenceAssembler;
        this.telemetry = telemetry;
        this.imageCreationService = imageCreationService;
    }

    /** 兼容既有单测的构造器：不注入参考生图编排，路由整体不生效。 */
    public ChatServiceImpl(GalleryService galleryService,
                           PictureAiProfileService pictureAiProfileService,
                           ChatMediaService chatMediaService,
                           ConversationLimitService conversationLimitService,
                           CurrentImageContext currentImageContext,
                           ToolProgressContext toolProgressContext,
                           TaskLedger taskLedger,
                           RecoveryPolicy recoveryPolicy,
                           WorkflowEngine workflowEngine,
                           MemoryContextBuilder memoryContextBuilder,
                           MemoryWriter memoryWriter,
                           TaskPromptBuilder taskPromptBuilder,
                           PromptBudgetManager promptBudgetManager,
                           RagService ragService,
                           PromptReferenceAssembler promptReferenceAssembler,
                           AgentTelemetry telemetry) {
        this(galleryService, pictureAiProfileService, chatMediaService, conversationLimitService,
                currentImageContext, toolProgressContext, taskLedger, recoveryPolicy, workflowEngine,
                memoryContextBuilder, memoryWriter, taskPromptBuilder, promptBudgetManager, ragService,
                promptReferenceAssembler, telemetry, null);
    }

    // ── 非流式入口 ──────────────────────────────────────────────────

    @Override
    public ChatResponseVO chat(ChatRequest request, String chatId) {
        String turnId = newTurnId(chatId);
        AgentTelemetry.AgentObservation turn = turnObservation(chatId, turnId);
        try (Observation.Scope ignored = turn.openScope()) {
            return chatObserved(request, chatId, turnId, turn);
        } catch (RuntimeException e) {
            turn.error(e);
            turn.lowCardinality(AgentObservationKeys.Low.OUTCOME, "error");
            throw e;
        } finally {
            turn.stop();
        }
    }

    private ChatResponseVO chatObserved(ChatRequest request, String chatId, String turnId,
                                        AgentTelemetry.AgentObservation turn) {
        conversationLimitService.checkLimit(chatId);
        GalleryPicture saved = autoSaveToCacheGallery(request);
        if (referenceImageRouteApplies(request)) {
            return referenceImageRoute(request, chatId, turnId);
        }
        TaskPlan plan = workflowEngine.plan(request, chatId, turnId);
        turn.lowCardinality(AgentObservationKeys.Low.TASK_TYPE,
                plan.taskType().name().toLowerCase(java.util.Locale.ROOT));
        String effectiveImageBase64 = resolveAnalysisImageBase64(request, plan);
        currentImageContext.bind(turnId, effectiveImageBase64);

        try {
            String rawUserText = request.message() != null ? request.message() : "";
            PreparedTurnContext prepared = prepareTurnContext(request, plan, chatId);
            String executionContext = prepared.executionContext();
            // The text model plans tool calls only. Vision analysis receives image bytes from
            // CurrentImageContext, while generation consumes RAG text; attaching media here
            // makes the text-only model reject otherwise valid generation requests.
            Media media = null;
            Map<String, Object> ctx = toolContext(chatId, turnId, request);
            ctx.put("imageBase64", effectiveImageBase64 != null ? effectiveImageBase64 : "");
            ctx.put("imageUrl", request.imageUrl() != null ? request.imageUrl() : "");
            AgentInput input = AgentInput.of(rawUserText, executionContext,
                    prepared.memoryMessages(), media, ctx, chatId, plan);

            AgentResult result = workflowEngine.execute(input, plan);
            if (result.isError()) {
                throw executionFailure(result.content());
            }
            String response = result.content();
            String effectiveResponse = executePlannedFallbackIfNeeded(plan, turnId, response);
            String safeResponse = verifyComposeAndRecover(effectiveResponse, turnId);
            VerificationResult verification = taskLedger.getVerification(turnId);
            turn.lowCardinality(AgentObservationKeys.Low.OUTCOME,
                    result.state() == AgentState.ERROR ? "error" : "success");
            writeTrustedMemoryObserved(chatId, turnId, rawUserText, safeResponse, verification,
                    request.referencePictureIds());

            ImageGeneratedEventVO imageData = toolProgressContext.getGeneratedImage(turnId);
            if (verification != null && verification.deliverable() && imageData != null) {
                return ChatResponseVO.imageGenerated(chatId, imageData.imageUrl(),
                        imageData.imageBase64(), safeResponse, imageData.pictureId(), imageData.savedToGallery());
            }
            return responseForVerification(chatId, safeResponse, verification);
        } finally {
            toolProgressContext.clear(turnId);
            taskLedger.clear(turnId);
            currentImageContext.clear(turnId);
        }
    }

    // ── 流式入口 ────────────────────────────────────────────────────

    @Override
    public Flux<StreamEventVO> chatStream(ChatRequest request, String chatId) {
        return Flux.defer(() -> {
            String turnId = newTurnId(chatId);
            AgentTelemetry.AgentObservation turn = turnObservation(chatId, turnId);
            long startedNanos = System.nanoTime();
            AtomicBoolean firstToken = new AtomicBoolean();
            AtomicBoolean failed = new AtomicBoolean();
            Flux<StreamEventVO> stream;
            try (Observation.Scope ignored = turn.openScope()) {
                stream = chatStreamObserved(request, chatId, turnId, turn, failed);
            } catch (RuntimeException e) {
                turn.error(e);
                turn.lowCardinality(AgentObservationKeys.Low.OUTCOME, "error");
                turn.stop();
                return Flux.error(e);
            }
            return stream
                    .doOnNext(event -> {
                        if ("token".equals(event.type()) && firstToken.compareAndSet(false, true)) {
                            Duration ttft = Duration.ofNanos(System.nanoTime() - startedNanos);
                            turn.event("response.first_token");
                            telemetry.record("agent.response.time.to.first.token", ttft,
                                    AgentObservationKeys.Low.OUTCOME, "success");
                        }
                    })
                    .doOnError(error -> {
                        failed.set(true);
                        turn.error(error);
                    })
                    .doFinally(signal -> finishStreamTurn(turn, signal, failed.get()))
                    .contextWrite(context -> context.put(
                            ObservationThreadLocalAccessor.KEY, turn.observation()));
        });
    }

    private Flux<StreamEventVO> chatStreamObserved(ChatRequest request, String chatId, String turnId,
                                                    AgentTelemetry.AgentObservation turn,
                                                    AtomicBoolean failed) {
        conversationLimitService.checkLimit(chatId);
        GalleryPicture saved = autoSaveToCacheGallery(request);
        if (referenceImageRouteApplies(request)) {
            return referenceImageStream(request, chatId, turnId);
        }
        TaskPlan plan = workflowEngine.plan(request, chatId, turnId);
        turn.lowCardinality(AgentObservationKeys.Low.TASK_TYPE,
                plan.taskType().name().toLowerCase(java.util.Locale.ROOT));
        String effectiveImageBase64 = resolveAnalysisImageBase64(request, plan);
        currentImageContext.bind(turnId, effectiveImageBase64);

        String rawUserText = request.message() != null ? request.message() : "";
        PreparedTurnContext prepared = prepareTurnContext(request, plan, chatId);
        String executionContext = prepared.executionContext();
        // See the non-streaming path: keep binary image input out of the text planner call.
        Media media = null;
        Map<String, Object> ctx = toolContext(chatId, turnId, request);
        ctx.put("imageBase64", effectiveImageBase64 != null ? effectiveImageBase64 : "");
        ctx.put("imageUrl", request.imageUrl() != null ? request.imageUrl() : "");
        AgentInput input = AgentInput.of(rawUserText, executionContext,
                prepared.memoryMessages(), media, ctx, chatId, plan);
        AgentExecutor executor = workflowEngine.selectExecutor(plan);

        StringBuilder accumulator = new StringBuilder();
        Sinks.Many<StreamEventVO> progressSink = Sinks.many().multicast().onBackpressureBuffer();
        toolProgressContext.bind(turnId, chatId, progressSink);

        Flux<StreamEventVO> eventFlux = workflowEngine.isManualExecution(plan)
                ? manualExecutionEvents(executor, input, accumulator, chatId, turnId, plan)
                : workflowEngine.stream(executor, input, plan)
                .concatMap(clientResponse -> {
                    Flux<StreamEventVO> events = Flux.empty();
                    ChatResponse cr = clientResponse.chatResponse();
                    if (cr == null) return events;

                    // Tool call signal — the model wants to invoke a function
                    if (cr.hasToolCalls()) {
                        List<AssistantMessage.ToolCall> calls = cr.getResult().getOutput().getToolCalls();
                        if (calls != null) {
                            for (var tc : calls) {
                                String label = toolLabel(tc.name());
                                log.info("[Stream] 工具调用 chatId={} tool={} argumentLength={}",
                                        chatId, tc.name(),
                                        tc.arguments() != null ? tc.arguments().length() : 0);
                                events = events.concatWith(
                                        Flux.just(StreamEventVO.toolCall(tc.name(), label, chatId)));
                            }
                        }
                    }

                    // Text content — regular token
                    String text = cr.getResult().getOutput().getText();
                    if (text != null && !text.isEmpty()) {
                        accumulator.append(text);
                        events = events.concatWith(Flux.just(StreamEventVO.token(text)));
                    }

                    return events;
                });

        Flux<StreamEventVO> doneEvent = Flux.defer(() -> {
            String fullText = accumulator.toString();
            String effectiveText = executePlannedFallbackIfNeeded(plan, turnId, fullText);
            String safeText = verifyComposeAndRecover(effectiveText, turnId);
            VerificationResult verification = taskLedger.getVerification(turnId);
            writeTrustedMemoryObserved(chatId, turnId, rawUserText, safeText, verification,
                    request.referencePictureIds());
            var snapshot = taskLedger.snapshot(turnId, recoveryPolicy);
            List<StreamEventVO> events = new java.util.ArrayList<>();
            events.add(StreamEventVO.taskVerified(chatId, snapshot));
            if (snapshot.recoveryAction() != null
                    && snapshot.recoveryAction().type()
                    != com.zzp.aiagent.agent.task.RecoveryActionType.NONE) {
                events.add(StreamEventVO.recoverySuggested(
                        chatId, snapshot.recoveryAction().message()));
            }
            events.add(StreamEventVO.done(
                    chatId, responseForVerification(chatId, safeText, verification)));
            return Flux.fromIterable(events);
        });

        Flux<StreamEventVO> mergedEvents = Flux.merge(
                progressSink.asFlux(),
                eventFlux.doFinally(signal -> toolProgressContext.complete(turnId))
        );

        return Flux.concat(
                Flux.just(StreamEventVO.chatId(chatId)),
                Flux.just(StreamEventVO.taskPlanned(chatId, taskLedger.snapshot(turnId, recoveryPolicy))),
                mergedEvents,
                doneEvent
        ).onErrorResume(e -> {
            failed.set(true);
            turn.error(e);
            String errorMsg;
            if (e instanceof BusinessException be) {
                log.warn("[Stream] 业务异常 chatId={} code={}", chatId, be.getCode());
                errorMsg = be.getMessage();
            } else {
                log.error("[Stream] 未知异常 chatId={}", chatId, e);
                errorMsg = "处理异常，请重试";
            }
            taskLedger.markVerifying(turnId);
            taskLedger.completeVerification(turnId, VerificationResult.failed(errorMsg));
            return Flux.just(
                    StreamEventVO.taskVerified(chatId, taskLedger.snapshot(turnId, recoveryPolicy)),
                    StreamEventVO.error(errorMsg));
        }).doFinally(signal -> {
            toolProgressContext.clear(turnId);
            taskLedger.clear(turnId);
            currentImageContext.clear(turnId);
        });
    }

    private Flux<StreamEventVO> manualExecutionEvents(AgentExecutor executor, AgentInput input,
                                                       StringBuilder accumulator, String chatId,
                                                       String turnId, TaskPlan plan) {
        return Flux.defer(() -> {
            AgentResult result = workflowEngine.execute(executor, input, plan);
            if (result.isError()) {
                return Flux.error(executionFailure(result.content()));
            }
            String content = result.content() != null ? result.content() : "";
            accumulator.append(content);

            List<StreamEventVO> events = new java.util.ArrayList<>();
            if (!content.isBlank()) {
                events.add(StreamEventVO.token(content));
            }
            return Flux.fromIterable(events);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private record PreparedTurnContext(String executionContext, List<org.springframework.ai.chat.messages.Message> memoryMessages) {}

    /**
     * Prepares RAG execution context and conversation memory in parallel via context-propagating
     * virtual threads when generation RAG is active, overlapping network/DB latencies without
     * losing OpenTelemetry trace spans or user identity.
     */
    private PreparedTurnContext prepareTurnContext(ChatRequest request, TaskPlan plan, String chatId) {
        if (!usesGenerationRag(plan)) {
            return new PreparedTurnContext(
                    buildExecutionContext(request, plan, chatId),
                    memoryContextBuilder.build(chatId));
        }
        var memoryFuture = com.zzp.aiagent.observability.ContextPropagatingExecutor.supplyAsync(
                () -> memoryContextBuilder.build(chatId));
        String executionContext = buildExecutionContext(request, plan, chatId);
        List<org.springframework.ai.chat.messages.Message> memoryMessages;
        try {
            memoryMessages = memoryFuture.join();
        } catch (RuntimeException e) {
            log.warn("[ChatService] 并行加载会话记忆失败，降级为同步读取: {}", e.getMessage());
            memoryMessages = memoryContextBuilder.build(chatId);
        }
        return new PreparedTurnContext(executionContext, memoryMessages);
    }

    private String buildExecutionContext(ChatRequest request, TaskPlan plan, String chatId) {
        String taskPrompt = promptBudgetManager.trimTask(taskPromptBuilder.build(plan));
        String referenceContext = promptBudgetManager.trimRag(buildRagContext(request, plan, chatId));
        if (taskPrompt.isBlank()) return referenceContext;
        if (referenceContext.isBlank()) return taskPrompt;
        return taskPrompt + "\n\n" + referenceContext;
    }

    private String buildRagContext(ChatRequest request, TaskPlan plan, String chatId) {
        if (!usesGenerationRag(plan)) {
            return buildSelectedReferenceContext(request.referencePictureIds());
        }
        ChatRequest normalized = withChatId(request, chatId);
        try {
            RagContext context = ragService.buildContext(normalized);
            if (context == null || context.isEmpty()) {
                return "";
            }
            return promptReferenceAssembler.assemble("本轮用户需求见后文。", context);
        } catch (RuntimeException error) {
            log.warn("[RAG] 上下文构建失败，降级为显式参考图 metadata errorType={}",
                    error.getClass().getName());
            return buildSelectedReferenceContext(request.referencePictureIds());
        }
    }

    private static boolean usesGenerationRag(TaskPlan plan) {
        return plan != null && (plan.taskType() == TaskType.IMAGE_GENERATION
                || plan.taskType() == TaskType.CREATIVE_WORKFLOW);
    }

    private static ChatRequest withChatId(ChatRequest request, String chatId) {
        return new ChatRequest(
                request.message(),
                chatId,
                request.generationMode(),
                request.imageBase64(),
                request.imageUrl(),
                request.mode(),
                request.referencePictureIds(),
                request.useGalleryRag(),
                request.referenceMode(),
                request.styleTemplateCode(),
                request.saveGeneratedToGallery());
    }

    private void writeTrustedMemoryObserved(String chatId, String turnId, String rawUserText,
                                            String safeResponse, VerificationResult verification,
                                            List<Long> referenceIds) {
        AgentTelemetry.AgentObservation observation = telemetry.start(AgentObservationNames.MEMORY_WRITE)
                .highCardinality(AgentObservationKeys.High.CHAT_ID, chatId)
                .highCardinality(AgentObservationKeys.High.TURN_ID, turnId);
        try (Observation.Scope ignored = observation.openScope()) {
            writeTrustedMemoryInternal(chatId, rawUserText, safeResponse, verification, referenceIds);
            observation.lowCardinality(AgentObservationKeys.Low.OUTCOME,
                    verification != null && verification.deliverable() ? "written" : "skipped");
        } catch (RuntimeException e) {
            observation.error(e);
            throw e;
        } finally {
            observation.stop();
        }
    }

    private void writeTrustedMemoryInternal(String chatId, String rawUserText, String safeResponse,
                                    VerificationResult verification, List<Long> referenceIds) {
        memoryWriter.writeVerifiedTurn(chatId, rawUserText, safeResponse, verification);
        if (verification != null && verification.deliverable()
                && referenceIds != null && !referenceIds.isEmpty()) {
            memoryWriter.writeResourceSummary(chatId,
                    "本轮使用图库图片 ID：" + referenceIds);
        }
    }

    private String verifyComposeAndRecover(String modelResponse, String turnId) {
        AgentTelemetry.AgentObservation verifier = telemetry.start(AgentObservationNames.VERIFIER)
                .highCardinality(AgentObservationKeys.High.TURN_ID, turnId);
        String composed;
        VerificationResult verification;
        try (Observation.Scope ignored = verifier.openScope()) {
            composed = ResponseComposer.composeVerified(modelResponse, taskLedger, turnId);
            verification = taskLedger.getVerification(turnId);
            verifier.lowCardinality(AgentObservationKeys.Low.VERIFICATION_STATUS,
                    verification != null
                            ? verification.status().name().toLowerCase(java.util.Locale.ROOT)
                            : "unavailable");
        } catch (RuntimeException e) {
            verifier.error(e);
            throw e;
        } finally {
            verifier.stop();
        }
        if (verification == null || verification.deliverable()) {
            return composed;
        }

        AgentTelemetry.AgentObservation recovery = telemetry.start(AgentObservationNames.RECOVERY)
                .highCardinality(AgentObservationKeys.High.TURN_ID, turnId);
        try (Observation.Scope ignored = recovery.openScope()) {
            var action = recoveryPolicy.decide(
                    taskLedger.getPlan(turnId), verification, taskLedger.getRecords(turnId));
            recovery.lowCardinality(AgentObservationKeys.Low.RECOVERY_TYPE,
                    action.type().name().toLowerCase(java.util.Locale.ROOT));
            if (action.type() == com.zzp.aiagent.agent.task.RecoveryActionType.NONE
                    || action.message() == null || action.message().isBlank()) {
                return composed;
            }
            return composed + "\n\n【恢复建议】" + action.message();
        } catch (RuntimeException e) {
            recovery.error(e);
            throw e;
        } finally {
            recovery.stop();
        }
    }

    private AgentTelemetry.AgentObservation turnObservation(String chatId, String turnId) {
        return telemetry.start(AgentObservationNames.TURN)
                .highCardinality(AgentObservationKeys.High.CHAT_ID, chatId)
                .highCardinality(AgentObservationKeys.High.TURN_ID, turnId);
    }

    private static String newTurnId(String chatId) {
        var accepted=com.zzp.aiagent.conversation.TurnExecutionContext.get();
        if(accepted!=null)return accepted.id().toString();
        return chatId + ":" + UUID.randomUUID();
    }

    private static void finishStreamTurn(AgentTelemetry.AgentObservation turn,
                                         SignalType signal, boolean failed) {
        if (signal == SignalType.CANCEL) {
            turn.lowCardinality(AgentObservationKeys.Low.OUTCOME, "cancelled")
                    .event("stream.cancelled");
        } else if (failed || signal == SignalType.ON_ERROR) {
            turn.lowCardinality(AgentObservationKeys.Low.OUTCOME, "error");
        } else {
            turn.lowCardinality(AgentObservationKeys.Low.OUTCOME, "success");
        }
        turn.stop();
    }

    private static ChatResponseVO responseForVerification(String chatId, String text,
                                                          VerificationResult verification) {
        if (verification == null) return ChatResponseVO.textOnly(chatId, text);
        return switch (verification.status()) {
            case PARTIAL_SUCCESS -> ChatResponseVO.partialSuccess(chatId, text);
            case NEED_MORE_INFO -> ChatResponseVO.needMoreInfo(chatId, text);
            default -> ChatResponseVO.textOnly(chatId, text);
        };
    }

    private static Map<String, Object> toolContext(String chatId, String turnId, ChatRequest request) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put(CurrentImageContext.CHAT_ID_CONTEXT_KEY, chatId);
        context.put(CurrentImageContext.TURN_ID_CONTEXT_KEY, turnId);
        context.put("generationDimensions", resolveGenerationDimensions(request.message()));
        context.put("generationStyle", resolveGenerationStyle(request.message()));
        if (request.saveGeneratedToGallery() != null) {
            context.put("saveGeneratedToGallery", request.saveGeneratedToGallery());
        }
        return context;
    }

    private static String resolveGenerationDimensions(String message) {
        String text = message != null ? message.toLowerCase() : "";
        if (containsAny(text, "竖版", "竖向", "portrait", "9:16")) {
            return "768x1344";
        }
        if (containsAny(text, "横版", "横向", "landscape", "16:9")) {
            return "1344x768";
        }
        return "1024x1024";
    }

    private static String resolveGenerationStyle(String message) {
        String text = message != null ? message.toLowerCase() : "";
        if (containsAny(text, "极简", "minimalist", "minimal")) return "minimalist";
        if (containsAny(text, "写实", "realistic", "photorealistic")) return "realistic";
        if (containsAny(text, "赛博朋克", "霓虹", "cyberpunk", "neon")) return "cyberpunk";
        if (containsAny(text, "插画", "illustration")) return "illustration";
        if (containsAny(text, "二次元", "动漫", "anime")) return "anime";
        if (containsAny(text, "水彩", "watercolor")) return "watercolor";
        if (containsAny(text, "水墨", "ink wash")) return "ink wash";
        if (containsAny(text, "油画", "oil painting")) return "oil painting";
        return "";
    }

    private static boolean containsAny(String text, String... values) {
        for (String value : values) {
            if (text.contains(value)) return true;
        }
        return false;
    }

    private static BusinessException executionFailure(String detail) {
        String text = detail == null ? "" : detail.toLowerCase(java.util.Locale.ROOT);
        if (text.contains("鉴权") || text.contains("401") || text.contains("unauthorized")) {
            return new BusinessException(ErrorCode.AI_AUTH_FAILED);
        }
        if (text.contains("频繁") || text.contains("429") || text.contains("too many requests")) {
            return new BusinessException(ErrorCode.AI_RATE_LIMIT);
        }
        if (text.contains("超时") || text.contains("timeout") || text.contains("timed out")) {
            return new BusinessException(ErrorCode.AI_TIMEOUT);
        }
        return new BusinessException(ErrorCode.AI_MODEL_UNAVAILABLE, "AI 执行失败，请稍后重试");
    }

    /**
     * Some models emit textual pseudo tool calls instead of real tool calls.
     * For deterministic, read-only tasks we can safely execute the backend action
     * and write authoritative evidence before verification.
     */
    private String executePlannedFallbackIfNeeded(TaskPlan plan, String turnId, String modelText) {
        if (plan == null || plan.taskType() != TaskType.GALLERY_SEARCH) {
            return modelText;
        }
        if (taskLedger.countSuccess(turnId, "searchGallery") > 0) {
            return modelText;
        }
        String query = extractPseudoGalleryQuery(modelText);
        if (query == null || query.isBlank()) {
            query = plan.userGoal();
        }
        return executeGallerySearchFallback(turnId, query, 5);
    }

    private String executeGallerySearchFallback(String turnId, String query, int limit) {
        String q = query != null ? query.strip() : "";
        Map<String, Object> input = Map.of("query", q, "limit", limit);
        taskLedger.beforeCall(turnId, "searchGallery", input);
        try {
            List<GalleryPicture> results = !q.isBlank() ? galleryService.search(q, limit) : List.of();
            taskLedger.recordSuccess(turnId, "searchGallery", input,
                    Map.of("resultCount", results.size()), ToolExecutionRecord.NONE);
            return formatGallerySearchResult(q, results);
        } catch (Exception e) {
            taskLedger.recordFailure(turnId, "searchGallery", input, e.getMessage());
            return "图库搜索失败：" + e.getMessage();
        }
    }

    private static String extractPseudoGalleryQuery(String text) {
        if (text == null) {
            return null;
        }
        Matcher matcher = PSEUDO_SEARCH_GALLERY.matcher(text);
        return matcher.matches() ? matcher.group(1).strip() : null;
    }

    private static String formatGallerySearchResult(String query, List<GalleryPicture> results) {
        if (results == null || results.isEmpty()) {
            return "图库中没有找到与「" + query + "」相关的图片。";
        }
        int showCount = Math.min(results.size(), 3);
        StringBuilder sb = new StringBuilder("找到 ").append(results.size())
                .append(" 张相关图片，前 ").append(showCount).append(" 张：\n");
        for (int i = 0; i < showCount; i++) {
            GalleryPicture picture = results.get(i);
            sb.append(i + 1).append(". [ID:").append(picture.id()).append("] ")
                    .append(picture.name() != null ? picture.name() : "未命名");
            if (picture.introduction() != null && !picture.introduction().isBlank()) {
                sb.append(" - ").append(picture.introduction());
            }
            sb.append("\n");
        }
        if (results.size() > showCount) {
            sb.append("其余 ").append(results.size() - showCount).append(" 张编号：");
            List<String> restIds = results.subList(showCount, results.size()).stream()
                    .map(p -> "[ID:" + p.id() + "] " + (p.name() != null ? p.name() : "未命名"))
                    .toList();
            sb.append(String.join("、", restIds));
        }
        return sb.toString().trim();
    }

    // ── G4.4 显式参考生图路由（最小接入） ──────────────────────────

    /**
     * T4 路由判据（收紧为 AND）：参考生图必须<b>同时</b>满足
     * {@code mode=image_generation} 且携带 1~3 张显式参考图。
     *
     * <p>相对 G4.4 的修正是删掉了 {@code || generationMethod=REFERENCE_IMAGE} 这一个 OR 分支：
     * 只有 {@code generationMethod} 的请求不再被当成参考生图（此前 chat/auto 模式会被误触发，
     * 绕过用户选择的工作模式）。此时按下列规则处理：
     * <ul>
     *   <li>显式声明 {@code REFERENCE_IMAGE} 却不在生图模式：契约自相矛盾，
     *       {@code PARAMS_ERROR}（不进入编排，也绝不静默降级去调用任何供应商）；</li>
     *   <li>其它情况（未声明方法、{@code AUTO}、{@code TEXT_TO_IMAGE}）：返回 {@code false}，
     *       继续走既有 agent/文生图链路，TokenHub 参考生图调用次数为 0。</li>
     * </ul>
     *
     * <p>当请求已经满足“生图模式 + 参考图”的候选条件时，feature flag 关闭或编排依赖
     * 不可用必须显式拒绝，不能静默退回旧 Agent/文生图链路。否则用户会误以为参考图已生效，
     * 同时产生一次无意义的普通文生图费用。
     *
     * <p>参考生图固定永久保存到图库（T4），显式 {@code saveGeneratedToGallery=false} 属契约冲突，
     * 在进入编排前就以 {@code PARAMS_ERROR} 拒绝。
     */
    private boolean referenceImageRouteApplies(ChatRequest request) {
        String mode = request.mode() == null ? "" : request.mode().trim().toLowerCase(java.util.Locale.ROOT);
        String method = request.generationMethod() == null
                ? "" : request.generationMethod().trim().toUpperCase(java.util.Locale.ROOT);
        boolean imageGenerationMode = ChatRequest.MODE_IMAGE_GENERATION.equals(mode);
        boolean referenceMethod = ChatRequest.GENERATION_METHOD_REFERENCE_IMAGE.equals(method);

        // AND 的第一半：不是生图模式就绝不进入参考生图编排，也不得调用 TokenHub。
        ThrowUtils.throwIf(referenceMethod && !imageGenerationMode, ErrorCode.PARAMS_ERROR,
                "generationMethod=REFERENCE_IMAGE 必须同时声明 mode=image_generation");
        if (!imageGenerationMode) {
            return false;
        }

        List<Long> referenceIds = request.referencePictureIds();
        if (referenceIds == null || referenceIds.isEmpty()) {
            return false;
        }
        if (ChatRequest.GENERATION_METHOD_TEXT_TO_IMAGE.equals(method)) {
            return false;
        }
        ThrowUtils.throwIf(imageCreationService == null || !imageCreationService.isReferenceImageEnabled(),
                ErrorCode.AI_MODEL_UNAVAILABLE, "参考生图未开放");
        // 参考生图结果一律永久保存：不接受显式关闭（true/null 均按保存处理）。
        ThrowUtils.throwIf(Boolean.FALSE.equals(request.saveGeneratedToGallery()), ErrorCode.PARAMS_ERROR,
                "参考生图固定保存到图库，不接受 saveGeneratedToGallery=false");
        return true;
    }

    /** 非流式参考生图：编排成功即返回 {@code image_generated}，失败按稳定业务码抛出。 */
    private ChatResponseVO referenceImageRoute(ChatRequest request, String chatId, String turnId) {
        ImageCreationService.ImageCreationResult result = imageCreationService.create(
                new ImageCreationService.ImageCreationCommand(
                        request.message(),
                        resolveGenerationDimensions(request.message()),
                        request.referencePictureIds(),
                        request.referenceBindings(),
                        request.generationMethod(),
                        turnId,
                        referenceGenerationKey(turnId),
                        // 风格模板引用直接透传：{@code system:<code>} / {@code user:<uuid>}，
                        // 也兼容旧裸系统 code；是否可用由 TemplatePromptAssembler 按 owner 解析。
                        request.styleTemplateCode()));
        String text = "已根据 " + result.referenceCount() + " 张参考图生成图片，并保存到图库。";
        writeTrustedMemoryObserved(chatId, turnId, request.message(), text,
                VerificationResult.success(text, Map.of("pictureId", result.pictureId())),
                request.referencePictureIds());
        // 参考生图固定永久保存：savedToGallery 恒为 true，返回值只暴露永久 pictureId/URL。
        return ChatResponseVO.imageGenerated(chatId, result.imageUrl(), null, text,
                result.pictureId(), true);
    }

    /** 流式参考生图：复用既有 SSE 事件类型，由 Controller 统一映射为 started/message/completed。 */
    private Flux<StreamEventVO> referenceImageStream(ChatRequest request, String chatId, String turnId) {
        return Flux.defer(() -> {
            ChatResponseVO response = referenceImageRoute(request, chatId, turnId);
            ImageGeneratedEventVO generated = new ImageGeneratedEventVO(
                    response.imageUrl(),
                    null,
                    request.message(),
                    null,
                    null,
                    resolveGenerationDimensions(request.message()),
                    null,
                    response.pictureId(),
                    true);
            return Flux.just(
                    StreamEventVO.chatId(chatId),
                    StreamEventVO.imageGenerated(chatId, generated),
                    StreamEventVO.token(response.message()),
                    StreamEventVO.done(chatId, response));
        });
    }

    /** 与文生图保存同源的 turn 级幂等键：同一 turn 重放不会产生第二张业务记录。 */
    private static String referenceGenerationKey(String turnId) {
        return "turn:" + turnId + ":generated";
    }

    // ── 公共工具 ────────────────────────────────────────────────────

    private String buildSelectedReferenceContext(List<Long> referenceIds) {
        if (referenceIds == null || referenceIds.isEmpty()) {
            return "";
        }

        Map<Long, GalleryPicture> pictureMap = new LinkedHashMap<>();
        try {
            for (GalleryPicture picture : galleryService.listByIds(referenceIds)) {
                if (picture != null && picture.id() != null) {
                    pictureMap.put(picture.id(), picture);
                }
            }
        } catch (Exception e) {
            log.warn("[SelectedRef] 批量读取图库参考图失败，降级为逐张读取: {}", e.getMessage());
            for (Long id : referenceIds) {
                try {
                    GalleryPicture picture = galleryService.getById(id);
                    if (picture != null && picture.id() != null) {
                        pictureMap.put(picture.id(), picture);
                    }
                } catch (Exception ignored) {
                    // Missing or inaccessible reference pictures are skipped.
                }
            }
        }

        if (pictureMap.isEmpty()) {
            return "";
        }

        Map<Long, PictureAiProfile> profileMap = new LinkedHashMap<>();
        try {
            List<PictureAiProfile> profiles = pictureAiProfileService.listByPictureIds(referenceIds);
            if (profiles != null) {
                for (PictureAiProfile profile : profiles) {
                    if (profile != null && profile.pictureId() != null) {
                        profileMap.put(profile.pictureId(), profile);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[SelectedRef] 读取参考图画像失败，降级为仅使用图库元数据: {}", e.getMessage());
        }

        StringBuilder sb = new StringBuilder("【用户从图库中选择了以下参考图片】\n");
        sb.append("这些图片是用户主动选择的参考图。如果用户要求参考上述/这些图片生成类似图片，以下信息视为足够详细；请直接基于参考图的风格、色彩、构图、光影和氛围生成，不要再要求用户补充细节，除非目标完全无法判断或内容不安全。\n");
        int index = 1;
        for (Long id : referenceIds) {
            GalleryPicture picture = pictureMap.get(id);
            if (picture == null) {
                sb.append("参考图").append(index++).append("：[ID:").append(id).append("]（未读取到详情）\n");
                continue;
            }
            sb.append("参考图").append(index++).append("：[ID:").append(picture.id()).append("] ")
                    .append(picture.name() != null ? picture.name() : "未命名").append("\n");
            appendReferenceMetadata(sb, picture);
            appendReferenceProfile(sb, profileMap.get(picture.id()));
        }
        return sb.toString().trim();
    }

    /**
     * Turns the first authorized gallery reference into vision input ONLY when the planned turn
     * actually requires image vision analysis, avoiding unnecessary COS/core downloads and Base64
     * encoding on text-to-image, search, or chat turns.
     */
    private String resolveAnalysisImageBase64(ChatRequest request, TaskPlan plan) {
        String uploaded = extractImageBase64(request);
        if (uploaded != null && !uploaded.isBlank()) return uploaded;
        if (!planNeedsVisionDownload(plan)) return null;
        List<Long> references = request.referencePictureIds();
        if (references == null || references.isEmpty()) return null;
        try {
            GalleryPicture picture = galleryService.listByIds(references).stream()
                    .filter(item -> item != null && item.id() != null).findFirst().orElse(null);
            if (picture == null) return null;
            byte[] bytes = galleryService.downloadPicture(picture.id());
            if (bytes == null || bytes.length == 0) return null;
            String format = picture.picFormat() != null ? picture.picFormat() : "png";
            return "data:image/" + format + ";base64," + Base64.getEncoder().encodeToString(bytes);
        } catch (RuntimeException error) {
            log.warn("[SelectedRef] 无法读取参考图用于分析 errorType={}", error.getClass().getSimpleName());
            return null;
        }
    }

    private static boolean planNeedsVisionDownload(TaskPlan plan) {
        if (plan == null) return false;
        if (plan.taskType() == TaskType.IMAGE_ANALYSIS) return true;
        return plan.steps() != null && plan.steps().stream()
                .anyMatch(step -> "analyzeImage".equals(step.toolName()));
    }

    private void appendReferenceMetadata(StringBuilder sb, GalleryPicture picture) {
        appendLine(sb, "  - 简介", picture.introduction());
        appendLine(sb, "  - 分类", picture.category());
        if (picture.tags() != null && !picture.tags().isEmpty()) {
            appendLine(sb, "  - 标签", String.join("、", picture.tags()));
        }
        appendLine(sb, "  - 格式", picture.picFormat());
        if (picture.picWidth() != null && picture.picHeight() != null) {
            appendLine(sb, "  - 尺寸", picture.picWidth() + "x" + picture.picHeight());
        }
        appendLine(sb, "  - 主色", picture.picColor());
        appendLine(sb, "  - 来源", picture.sourceType());
    }

    private void appendReferenceProfile(StringBuilder sb, PictureAiProfile profile) {
        if (profile == null) {
            appendLine(sb, "  - AI画像", "未分析");
            return;
        }
        appendLine(sb, "  - 视觉主体", profile.subject());
        appendLine(sb, "  - 场景", profile.scene());
        appendLine(sb, "  - 风格", profile.style());
        appendLine(sb, "  - 色彩", profile.colors());
        appendLine(sb, "  - 构图", profile.composition());
        appendLine(sb, "  - 光影", profile.lighting());
        appendLine(sb, "  - 氛围", profile.mood());
        appendLine(sb, "  - 画像提示词", profile.imagePrompt());
        appendLine(sb, "  - 检索文本", profile.indexText());
    }

    private void appendLine(StringBuilder sb, String label, String value) {
        if (value != null && !value.isBlank()) {
            sb.append(label).append("：").append(value).append("\n");
        }
    }

    /**
     * Auto-save uploaded image to cache gallery so the model can reference it later.
     */
    private GalleryPicture autoSaveToCacheGallery(ChatRequest request) {
        if (!hasImage(request)) return null;
        try {
            String imageBase64 = request.imageBase64();
            if (imageBase64 != null && !imageBase64.isBlank()) {
                GalleryUploadRequest uploadReq = new GalleryUploadRequest(
                        imageBase64,
                        "chat-image-" + System.currentTimeMillis(),
                        null, null, null, null,
                        StorageLocation.CACHE
                );
                GalleryPicture saved = galleryService.upload(uploadReq);
                log.info("[ChatService] 图片自动存入缓存图库 pictureId={} name={}", saved.id(), saved.name());
                return saved;
            }
        } catch (Exception e) {
            log.warn("[ChatService] 自动入库失败，降级为直接发送: {}", e.getMessage());
        }
        return null;
    }

    private boolean hasImage(ChatRequest request) {
        return (request.imageBase64() != null && !request.imageBase64().isBlank())
                || (request.imageUrl() != null && !request.imageUrl().isBlank());
    }

    /**
     * Extract raw base64 image data from the request for the {@code analyzeImage} tool.
     */
    private String extractImageBase64(ChatRequest request) {
        if (request.imageBase64() == null || request.imageBase64().isBlank()) {
            return null;
        }
        String data = request.imageBase64().strip();
        // Strip data URL prefix if present (e.g. "data:image/png;base64,")
        int comma = data.indexOf(',');
        if (data.startsWith("data:image/") && comma >= 0) {
            return data.substring(comma + 1);
        }
        return data;
    }

    /**
     * Human-readable label for tool call progress display.
     */
    private static String toolLabel(String toolName) {
        return switch (toolName) {
            case "searchGallery" -> "正在搜索图库";
            case "getPictureInfo" -> "正在获取图片详情";
            case "analyzeImage" -> "正在分析图片";
            case "generateImage" -> "正在生成图片";
            case "listStyleTemplates" -> "正在查询风格模板";
            case "manageFavorite" -> "正在更新收藏";
            case "webSearch" -> "正在搜索网页";
            case "imageSearch" -> "正在搜索网络图片";
            case "webFetch" -> "正在抓取网页";
            case "downloadImage" -> "正在下载图片";
            case "searchAndDownload" -> "正在搜索并下载图片";
            case "importImage" -> "正在导入图片";
            default -> "正在调用 " + toolName;
        };
    }
}
