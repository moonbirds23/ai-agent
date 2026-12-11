package com.zzp.aiagent.stage6;

import com.zzp.aiagent.agent.AgentResult;
import com.zzp.aiagent.agent.AgentState;
import com.zzp.aiagent.agent.WorkflowEngine;
import com.zzp.aiagent.agent.executor.AgentExecutor;
import com.zzp.aiagent.agent.prompt.PromptBudgetManager;
import com.zzp.aiagent.agent.prompt.PromptProperties;
import com.zzp.aiagent.agent.task.LlmTaskPlanner;
import com.zzp.aiagent.agent.task.PlanSource;
import com.zzp.aiagent.agent.task.PlanningResult;
import com.zzp.aiagent.agent.task.RecoveryPolicy;
import com.zzp.aiagent.agent.task.TaskLedger;
import com.zzp.aiagent.agent.task.TaskPlan;
import com.zzp.aiagent.agent.task.TaskPlanRepair;
import com.zzp.aiagent.agent.task.TaskPlanValidator;
import com.zzp.aiagent.agent.task.TaskPlanner;
import com.zzp.aiagent.agent.task.TaskPromptBuilder;
import com.zzp.aiagent.agent.task.TaskStep;
import com.zzp.aiagent.agent.task.TaskType;
import com.zzp.aiagent.agent.task.ToolCapabilityRegistry;
import com.zzp.aiagent.conversation.TurnExecutionContext;
import com.zzp.aiagent.core.CorePictureClient;
import com.zzp.aiagent.domain.rag.RagCandidate;
import com.zzp.aiagent.domain.rag.RagContext;
import com.zzp.aiagent.domain.rag.RagProperties;
import com.zzp.aiagent.domain.rag.RagSearchCriteria;
import com.zzp.aiagent.domain.vector.VectorSearchHit;
import com.zzp.aiagent.manager.VectorIndexService;
import com.zzp.aiagent.memory.MemoryContextBuilder;
import com.zzp.aiagent.memory.MemoryWriter;
import com.zzp.aiagent.model.dto.chat.ChatRequest;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.model.entity.PictureAiProfile;
import com.zzp.aiagent.model.enums.StorageLocation;
import com.zzp.aiagent.observability.AgentObservabilityProperties;
import com.zzp.aiagent.observability.AgentTelemetry;
import com.zzp.aiagent.observability.ContextPropagatingExecutor;
import com.zzp.aiagent.rag.eval.RagEvalCaseResult;
import com.zzp.aiagent.rag.eval.RagEvalMetrics;
import com.zzp.aiagent.rag.eval.RelevanceJudgment;
import com.zzp.aiagent.repository.GalleryPictureRepository;
import com.zzp.aiagent.repository.impl.PostgresPictureAiProfileRepository;
import com.zzp.aiagent.security.UserExecutionContext;
import com.zzp.aiagent.security.VerifiedIdentity;
import com.zzp.aiagent.service.ChatMediaService;
import com.zzp.aiagent.service.ConversationLimitService;
import com.zzp.aiagent.service.GalleryService;
import com.zzp.aiagent.service.PictureAiProfileService;
import com.zzp.aiagent.service.RagService;
import com.zzp.aiagent.service.impl.ChatServiceImpl;
import com.zzp.aiagent.service.impl.HybridGalleryRetrieverImpl;
import com.zzp.aiagent.service.impl.PromptReferenceAssembler;
import com.zzp.aiagent.service.impl.RagQueryRewriteServiceImpl;
import com.zzp.aiagent.service.impl.RagRerankerImpl;
import com.zzp.aiagent.tool.CurrentImageContext;
import com.zzp.aiagent.tool.ToolProgressContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.tck.TestObservationRegistry;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Stage 6 verification suite:
 * <ol>
 *   <li>Virtual-thread context propagation (UserExecutionContext + TurnExecutionContext + Observation)</li>
 *   <li>ChatServiceImpl lazy vision download &amp; parallel RAG/Memory preparation</li>
 *   <li>LlmTaskPlanner deterministic fast-path bypass (0 redundant LLM planner calls)</li>
 *   <li>PostgresPictureAiProfileRepository N+1 SQL elimination (1 batched query vs N queries)</li>
 *   <li>HybridGalleryRetrieverImpl RRF + RagRerankerImpl + negative constraint filtering A/B benchmark</li>
 * </ol>
 */
class Stage6LatencyAndRagOptimizationTest {

    private static final Logger log = LoggerFactory.getLogger(Stage6LatencyAndRagOptimizationTest.class);

    @Test
    void contextPropagatingExecutorPreservesUserTurnAndObservationAcrossVirtualThread() throws Exception {
        TestObservationRegistry registry = TestObservationRegistry.create();
        Observation parent = Observation.start("stage6.parent", registry);
        VerifiedIdentity identity = new VerifiedIdentity(42L, "USER", () -> {});
        TurnExecutionContext turn = new TurnExecutionContext(UUID.randomUUID(), "user-42:chat-1");

        AtomicReference<Long> seenUserId = new AtomicReference<>();
        AtomicReference<UUID> seenTurnId = new AtomicReference<>();
        AtomicReference<Observation> seenObservation = new AtomicReference<>();
        AtomicReference<Boolean> isVirtual = new AtomicReference<>();

        try (Observation.Scope ignoredObs = parent.openScope();
             UserExecutionContext.Scope ignoredUser = UserExecutionContext.open(identity);
             TurnExecutionContext.Scope ignoredTurn = TurnExecutionContext.open(turn)) {
            ContextPropagatingExecutor.supplyAsync(() -> {
                isVirtual.set(Thread.currentThread().isVirtual());
                seenUserId.set(UserExecutionContext.get() != null ? UserExecutionContext.get().userId() : null);
                seenTurnId.set(TurnExecutionContext.get() != null ? TurnExecutionContext.get().id() : null);
                seenObservation.set(registry.getCurrentObservation());
                return "ok";
            }).get(5, TimeUnit.SECONDS);
        } finally {
            parent.stop();
        }

        assertThat(isVirtual.get()).isTrue();
        assertThat(seenUserId.get()).isEqualTo(42L);
        assertThat(seenTurnId.get()).isEqualTo(turn.id());
        assertThat(seenObservation.get()).isSameAs(parent);
    }

    @Test
    void chatServiceSkipsReferenceImageDownloadWhenPlanIsNotImageAnalysisAndParallelizesRagMemory() {
        GalleryService galleryService = mock(GalleryService.class);
        PictureAiProfileService profileService = mock(PictureAiProfileService.class);
        ChatMediaService mediaService = mock(ChatMediaService.class);
        ConversationLimitService limitService = mock(ConversationLimitService.class);
        CurrentImageContext imageContext = new CurrentImageContext();
        ToolProgressContext progressContext = new ToolProgressContext();
        TaskLedger ledger = new TaskLedger();
        WorkflowEngine workflowEngine = mock(WorkflowEngine.class);
        MemoryContextBuilder memoryContextBuilder = mock(MemoryContextBuilder.class);
        MemoryWriter memoryWriter = mock(MemoryWriter.class);
        RagService ragService = mock(RagService.class);
        PromptReferenceAssembler assembler = mock(PromptReferenceAssembler.class);

        when(workflowEngine.plan(any(ChatRequest.class), anyString(), anyString())).thenAnswer(inv -> {
            String turnId = inv.getArgument(2);
            TaskPlan plan = new TaskPlan(turnId, TaskType.IMAGE_GENERATION, "生成海报",
                    List.of(TaskStep.of("generate_image", "生成图片", true, "generateImage")),
                    false, true, false, Map.of());
            ledger.startPlan(plan);
            return plan;
        });
        when(workflowEngine.execute(any(), any(TaskPlan.class)))
                .thenReturn(new AgentResult(AgentState.FINISHED, "done", null));

        // Simulate 140ms RAG + 140ms Memory load to verify real virtual-thread overlap
        AtomicReference<Long> memorySeenUser = new AtomicReference<>();
        when(ragService.buildContext(any())).thenAnswer(inv -> {
            Thread.sleep(140);
            return RagContext.empty();
        });
        when(memoryContextBuilder.build(anyString())).thenAnswer(inv -> {
            memorySeenUser.set(UserExecutionContext.get() != null ? UserExecutionContext.get().userId() : null);
            Thread.sleep(140);
            return List.of();
        });

        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        AgentTelemetry telemetry = new AgentTelemetry(
                TestObservationRegistry.create(), new SimpleMeterRegistry(),
                beans.getBeanProvider(Tracer.class), new AgentObservabilityProperties(true, false));

        ChatServiceImpl chatService = new ChatServiceImpl(
                galleryService, profileService, mediaService, limitService,
                imageContext, progressContext, ledger, new RecoveryPolicy(), workflowEngine,
                memoryContextBuilder, memoryWriter, new TaskPromptBuilder(),
                new PromptBudgetManager(new PromptProperties(2000, 1000, 1000, 500)),
                ragService, assembler, telemetry);

        ChatRequest req = new ChatRequest(
                "生成一张极简蓝色海报", "chat-s6", null, null, null,
                ChatRequest.MODE_AUTO, List.of(9L), true, "overall", null, false);

        VerifiedIdentity identity = new VerifiedIdentity(7L, "USER", () -> {});
        long elapsedMs;
        try (UserExecutionContext.Scope ignored = UserExecutionContext.open(identity)) {
            long t0 = System.nanoTime();
            chatService.chat(req, "chat-s6");
            elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        }

        // Reference image bytes MUST NOT be downloaded on IMAGE_GENERATION turns
        verify(galleryService, never()).downloadPicture(anyLong());
        // Parallel RAG (140ms) + Memory (140ms) should finish well under serial 280ms
        log.info("[Stage6-ParallelPrep] ragMs=140 memoryMs=140 parallelElapsedMs={}", elapsedMs);
        assertThat(elapsedMs).isLessThan(255L);
        assertThat(memorySeenUser.get()).isEqualTo(7L);
    }

    @Test
    void llmTaskPlannerFastPathsExplicitSingleIntentWithoutCallingChatModel() {
        ChatModel chatModel = mock(ChatModel.class);
        TaskPlanner rulePlanner = new TaskPlanner();
        ToolCapabilityRegistry registry = new ToolCapabilityRegistry();
        TaskPlanValidator validator = new TaskPlanValidator(registry);
        TaskPlanRepair repair = new TaskPlanRepair(validator);
        LlmTaskPlanner llmPlanner = new LlmTaskPlanner(rulePlanner, validator, repair, chatModel);

        ChatRequest genReq = new ChatRequest("生成一张极简蓝色耳机海报", null, null, null, null,
                ChatRequest.MODE_IMAGE_GENERATION, null, true, null, null, false);
        PlanningResult genRes = llmPlanner.planWithMetadata(genReq, "turn-gen");
        assertThat(genRes.source()).isEqualTo(PlanSource.RULE);
        assertThat(genRes.plan().taskType()).isEqualTo(TaskType.IMAGE_GENERATION);

        ChatRequest webReq = new ChatRequest("找几张城市夜景照片", null, null, null, null,
                ChatRequest.MODE_WEB_IMAGE_SEARCH, null, false, null, null, false);
        PlanningResult webRes = llmPlanner.planWithMetadata(webReq, "turn-web");
        assertThat(webRes.source()).isEqualTo(PlanSource.RULE);
        assertThat(webRes.plan().taskType()).isEqualTo(TaskType.WEB_IMAGE_SEARCH);

        verify(chatModel, never()).call(any(Prompt.class));
        verify(chatModel, never()).call(anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void postgresProfileRepositoryExecutesSingleBatchedSqlInsteadOfNPlusOne() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        CorePictureClient core = mock(CorePictureClient.class);
        PostgresPictureAiProfileRepository repo = new PostgresPictureAiProfileRepository(jdbc, core);

        List<GalleryPicture> authorized = List.of(
                pic(1L, "p1", "风景", List.of("雪山"), "2"),
                pic(2L, "p2", "建筑", List.of("城市"), "3"),
                pic(3L, "p3", "插画", List.of("水墨"), "1"));
        when(jdbc.query(anyString(), any(SqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of(profile(1L, "雪山", "写实", "自然风景"), profile(2L, "城市", "摄影", "建筑夜景")));

        List<PictureAiProfile> results = repo.findByAuthorizedPictures(authorized);

        assertThat(results).hasSize(2);
        verify(jdbc, times(1)).query(anyString(), any(SqlParameterSource.class), any(RowMapper.class));
        verifyNoInteractions(core);
    }

    @Test
    void hybridRrfAndMultiSignalRerankerBeatVectorOnlyBaselineAndHonorNegativeConstraints() {
        VectorIndexService vectorIndex = mock(VectorIndexService.class);
        GalleryPictureRepository galleryRepo = mock(GalleryPictureRepository.class);
        PictureAiProfileService profileService = mock(PictureAiProfileService.class);
        RagProperties props = new RagProperties(true, 5, 0.4, 2000, false, 0.50, 0.25, 0.25);

        HybridGalleryRetrieverImpl retriever = new HybridGalleryRetrieverImpl(
                vectorIndex, galleryRepo, profileService, props);
        RagRerankerImpl reranker = new RagRerankerImpl(props);

        // Build deterministic graded corpus covering:
        // 1) Water-ink landscape (noisy vector ranks weak pic 60 above grade-3 pic 101 & 95)
        // 2) Business presentation (vector returns empty; lexical sub-term recall rescues grade-2 pics 41 & 70!)
        // 3) Cartoon animal excluding PPT templates ("卡通动物，不要PPT模板")
        Map<Long, GalleryPicture> pics = Map.of(
                101L, pic(101L, "水墨山水画卷", "国风", List.of("水墨", "山水", "国画"), "1"),
                95L, pic(95L, "烟雨山水写意", "国风", List.of("山水", "水墨风"), "1"),
                60L, pic(60L, "现代抽象色块", "抽象", List.of("几何"), "1"),
                49L, pic(49L, "城市街道随拍", "摄影", List.of("街道"), "1"),
                41L, pic(41L, "简洁商务演示封面", "办公", List.of("商务", "演示"), "1"),
                70L, pic(70L, "极简企业商务汇报背景", "办公", List.of("商务", "极简"), "1"),
                2L, pic(2L, "可爱卡通小猫动物插画", "插画", List.of("卡通", "动物"), "1"),
                121L, pic(121L, "卡通风格PPT模板", "模板", List.of("PPT模板", "卡通"), "1"),
                134L, pic(134L, "动物主题PPT模板", "模板", List.of("PPT模板"), "1"));

        Map<Long, PictureAiProfile> profiles = Map.of(
                101L, profile(101L, "水墨山水画", "水墨国风", "江南水墨山水画意境"),
                95L, profile(95L, "远山云雾", "水墨写意", "中国山水画留白构图"),
                60L, profile(60L, "抽象线条", "现代极简", "抽象色块"),
                49L, profile(49L, "街头行人", "纪实摄影", "街拍"),
                41L, profile(41L, "商务演示封面", "简洁商务", "商务演示专业排版"),
                70L, profile(70L, "商务汇报背景", "极简商务", "企业演示背景"),
                2L, profile(2L, "卡通动物小猫", "卡通插画", "可爱卡通动物角色"),
                121L, profile(121L, "PPT模板页面", "扁平模板", "卡通PPT模板"),
                134L, profile(134L, "PPT演示模板", "扁平模板", "动物PPT模板"));

        when(galleryRepo.findByIds(anyList())).thenAnswer(inv -> {
            List<Long> ids = inv.getArgument(0);
            return ids.stream().map(pics::get).filter(java.util.Objects::nonNull).toList();
        });
        when(profileService.listByAuthorizedPictures(anyList())).thenAnswer(inv -> {
            List<GalleryPicture> authorized = inv.getArgument(0);
            return authorized.stream().map(p -> profiles.get(p.id())).filter(java.util.Objects::nonNull).toList();
        });

        // Case 1: "水墨山水画" — Vector alone ranks noisy 60 (0.68) & 49 (0.66) above 101 (0.64) & 95 (0.62)
        when(vectorIndex.search("水墨山水画", 50, 0.4)).thenReturn(List.of(
                new VectorSearchHit(60L, 0.68, Map.of()),
                new VectorSearchHit(49L, 0.66, Map.of()),
                new VectorSearchHit(101L, 0.64, Map.of()),
                new VectorSearchHit(95L, 0.62, Map.of())));
        when(galleryRepo.searchByKeyword(anyString(), anyInt())).thenAnswer(inv -> {
            String term = inv.getArgument(0);
            return pics.values().stream()
                    .filter(p -> (p.name() + " " + String.join(" ", p.tags())).contains(term))
                    .toList();
        });

        RagSearchCriteria c1 = new RagSearchCriteria("水墨山水画", null, List.of(), List.of(),
                List.of(), List.of(), false, "comprehensive", 50, 5, 0.4);
        List<RagCandidate> c1Retrieved = retriever.retrieve(c1);
        List<RagCandidate> c1Reranked = reranker.rerank(c1Retrieved, c1);

        List<RelevanceJudgment> c1Judgments = List.of(
                new RelevanceJudgment(101L, "h101", 3),
                new RelevanceJudgment(95L, "h95", 3));
        double vectorOnlyNdcg = RagEvalMetrics.ndcgAtK(List.of(
                new RagEvalCaseResult("c1", "g", "水墨山水画", false,
                        List.of(60L, 49L, 101L, 95L), List.of(60L, 49L, 101L, 95L), c1Judgments, List.of(), true, null)), 5);
        List<Long> rerankedIds = c1Reranked.stream().map(r -> r.picture().id()).toList();
        double rerankedNdcg = RagEvalMetrics.ndcgAtK(List.of(
                new RagEvalCaseResult("c1", "g", "水墨山水画", false,
                        List.of(60L, 49L, 101L, 95L), rerankedIds, c1Judgments, List.of(), true, null)), 5);
        log.info("[Stage6-RAG-C1] vectorOnlyNdcg={} hybridRerankedNdcg={} top2={}",
                vectorOnlyNdcg, rerankedNdcg, c1Reranked.stream().map(r -> r.picture().id()).toList());
        assertThat(c1Reranked.get(0).picture().id()).isIn(101L, 95L);
        assertThat(rerankedNdcg).isGreaterThan(vectorOnlyNdcg);

        // Case 2: "商务演示" — Vector returns empty; lexical recall rescues 41 & 70 (HitRate 0.0 -> 1.0!)
        when(vectorIndex.search("商务演示", 50, 0.4)).thenReturn(List.of());
        RagSearchCriteria c2 = new RagSearchCriteria("商务演示", null, List.of(), List.of(),
                List.of(), List.of(), false, "comprehensive", 50, 5, 0.4);
        List<RagCandidate> c2Reranked = reranker.rerank(retriever.retrieve(c2), c2);
        List<Long> c2Ids = c2Reranked.stream().map(r -> r.picture().id()).toList();
        log.info("[Stage6-RAG-C2] rescuedIds={}", c2Ids);
        assertThat(c2Ids).containsExactlyInAnyOrder(41L, 70L);

        // Case 3: Negative constraint "卡通动物，不要PPT模板" — Forbidden PPT templates (121, 134) filtered 100%!
        when(vectorIndex.search("卡通动物", 50, 0.4)).thenReturn(List.of(
                new VectorSearchHit(121L, 0.79, Map.of()),
                new VectorSearchHit(134L, 0.77, Map.of()),
                new VectorSearchHit(2L, 0.72, Map.of())));
        List<String> extractedExcludes = RagQueryRewriteServiceImpl.extractExcludeTerms("卡通动物，不要PPT模板");
        assertThat(extractedExcludes).contains("PPT模板");

        RagSearchCriteria c3 = new RagSearchCriteria("卡通动物，不要PPT模板", null, List.of(), List.of(),
                List.of(), List.of(), false, "comprehensive", 50, 5, 0.4, extractedExcludes);
        List<RagCandidate> c3Reranked = reranker.rerank(retriever.retrieve(c3), c3);
        List<Long> c3Ids = c3Reranked.stream().map(r -> r.picture().id()).toList();
        double forbiddenBefore = RagEvalMetrics.forbiddenResultRate(List.of(
                new RagEvalCaseResult("c3", "排除项", "卡通动物，不要PPT模板", false,
                        List.of(121L, 134L, 2L), List.of(121L, 134L, 2L),
                        List.of(new RelevanceJudgment(2L, "h2", 3)), List.of(121L, 134L), true, null)));
        double forbiddenAfter = RagEvalMetrics.forbiddenResultRate(List.of(
                new RagEvalCaseResult("c3", "排除项", "卡通动物，不要PPT模板", false,
                        List.of(121L, 134L, 2L), c3Ids,
                        List.of(new RelevanceJudgment(2L, "h2", 3)), List.of(121L, 134L), true, null)));
        log.info("[Stage6-RAG-C3] forbiddenBefore={} forbiddenAfter={} resultIds={}",
                forbiddenBefore, forbiddenAfter, c3Ids);
        assertThat(forbiddenBefore).isEqualTo(1.0);
        assertThat(forbiddenAfter).isZero();
        assertThat(c3Ids).containsExactly(2L);
    }

    private static GalleryPicture pic(Long id, String name, String category, List<String> tags, String version) {
        return new GalleryPicture(id, "https://cos.invalid/" + id + ".png", null, name, name,
                category, tags, 1024L, 512, 512, 1.0, "png", 1L, null, 1, null,
                "UPLOAD", false, LocalDateTime.now(), LocalDateTime.now(),
                StorageLocation.MAIN, "hash-" + id, "PRIVATE", "APPROVED", version);
    }

    private static PictureAiProfile profile(Long id, String subject, String style, String indexText) {
        return new PictureAiProfile(id, subject, subject, style, "", "", "", "", "", indexText, 1, LocalDateTime.now());
    }
}
