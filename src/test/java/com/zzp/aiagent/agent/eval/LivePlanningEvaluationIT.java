package com.zzp.aiagent.agent.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.agent.task.LlmTaskPlanner;
import com.zzp.aiagent.agent.task.PlanningResult;
import com.zzp.aiagent.agent.task.TaskPlan;
import com.zzp.aiagent.agent.task.TaskPlanRepair;
import com.zzp.aiagent.agent.task.TaskPlanValidator;
import com.zzp.aiagent.agent.task.TaskPlanner;
import com.zzp.aiagent.agent.task.TaskStep;
import com.zzp.aiagent.agent.task.ToolCapabilityRegistry;
import com.zzp.aiagent.model.dto.chat.ChatRequest;
import com.zzp.aiagent.observability.AgentObservationKeys;
import com.zzp.aiagent.observability.AgentObservationNames;
import com.zzp.aiagent.observability.AgentObservabilityProperties;
import com.zzp.aiagent.observability.AgentTelemetry;
import io.micrometer.observation.Observation;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ActiveProfiles;

import java.io.InputStream;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real-model planning evaluation. Explicit only, non-gating, and tool-free.
 */
@SpringBootTest(classes = LivePlanningEvaluationIT.Config.class)
@ActiveProfiles("local")
@EnabledIfSystemProperty(named = "agent.eval.live.enabled", matches = "true")
class LivePlanningEvaluationIT {

    private static final int REPETITIONS = 3;
    private static final String DATASET = "agent-eval-v1-live-planning";
    private static final String MODEL = "glm-4-flash";

    @org.springframework.beans.factory.annotation.Autowired
    private LlmTaskPlanner planner;

    @org.springframework.beans.factory.annotation.Autowired
    private AgentTelemetry telemetry;

    @org.springframework.beans.factory.annotation.Autowired
    private AgentEvalTraceSupport tracing;

    @Test
    void evaluateTenPlanningCasesThreeTimes() throws Exception {
        AgentEvalDatasetLoader.LoadResult dataset =
                AgentEvalDatasetLoader.fromClasspath("agent-eval/v1").loadAndValidate();
        assertThat(dataset.errors()).isEmpty();
        List<String> selectedIds = loadSelectedIds();
        assertThat(selectedIds).hasSize(10).doesNotHaveDuplicates();
        List<AgentEvalCase> selected = selectedIds.stream()
                .map(id -> dataset.cases().stream()
                        .filter(item -> item.caseId().equals(id))
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("Unknown live case: " + id)))
                .toList();

        List<LivePlanningEvalReport.CaseSummary> summaries = new ArrayList<>();
        String evalRunId = "live-" + UUID.randomUUID();
        long totalLatency = 0;
        int passedAttempts = 0;
        for (AgentEvalCase evalCase : selected) {
            List<LivePlanningEvalReport.Attempt> attempts = new ArrayList<>();
            for (int repetition = 1; repetition <= REPETITIONS; repetition++) {
                String turnId = evalRunId + ":" + evalCase.caseId() + ":" + repetition;
                long startedAt = System.currentTimeMillis();
                PlanningResult planning;
                String traceId;
                try (AgentTelemetry.AgentObservation root =
                             telemetry.start(AgentObservationNames.EVAL_ATTEMPT)
                                     .highCardinality(AgentObservationKeys.High.EVAL_RUN_ID, evalRunId)
                                     .highCardinality(AgentObservationKeys.High.EVAL_CASE_ID, evalCase.caseId())
                                     .highCardinality(AgentObservationKeys.High.EVAL_ATTEMPT, repetition)
                                     .highCardinality(AgentObservationKeys.High.TURN_ID, turnId);
                     Observation.Scope ignored = root.openScope()) {
                    traceId = telemetry.currentTraceId();
                    planning = planner.planWithMetadata(request(evalCase), turnId);
                }
                long latency = System.currentTimeMillis() - startedAt;
                totalLatency += latency;
                LivePlanningEvalReport.Attempt attempt =
                        evaluateAttempt(evalRunId, evalCase, planning, repetition,
                                turnId, traceId, latency, tracing.spans(traceId));
                attempts.add(attempt);
                if (attempt.passed()) {
                    passedAttempts++;
                }
            }
            int casePassed = (int) attempts.stream()
                    .filter(LivePlanningEvalReport.Attempt::passed).count();
            int signatures = (int) attempts.stream()
                    .map(LivePlanningEvalReport.Attempt::planSignature)
                    .distinct().count();
            summaries.add(new LivePlanningEvalReport.CaseSummary(
                    evalCase.caseId(), evalCase.group(), casePassed,
                    rate(casePassed, REPETITIONS), signatures == 1,
                    signatures, attempts));
        }

        int totalAttempts = selected.size() * REPETITIONS;
        int fullyPassing = (int) summaries.stream()
                .filter(item -> item.passedAttempts() == REPETITIONS).count();
        int exactStable = (int) summaries.stream()
                .filter(LivePlanningEvalReport.CaseSummary::exactPlanStable).count();
        LivePlanningEvalReport report = new LivePlanningEvalReport(
                evalRunId, DATASET, MODEL, REPETITIONS, selected.size(), totalAttempts,
                passedAttempts, rate(passedAttempts, totalAttempts),
                fullyPassing, rate(fullyPassing, selected.size()),
                exactStable, rate(exactStable, selected.size()),
                totalLatency, summaries);

        String timestamp = LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        LivePlanningEvalWriter.Paths paths = LivePlanningEvalWriter.write(
                Path.of("target", "agent-eval", "live-planning", timestamp), report);
        System.out.printf(
                "[LivePlanningEval] attempts=%d/%d contract=%.2f%% cases=%d/%d exactStable=%d/%d%n",
                report.passedAttempts(), report.totalAttempts(),
                report.contractPassRate() * 100,
                report.fullyPassingCases(), report.totalCases(),
                report.exactStableCases(), report.totalCases());
        System.out.println("[LivePlanningEval] report=" + paths.markdown().toAbsolutePath());
    }

    private static LivePlanningEvalReport.Attempt evaluateAttempt(
            String evalRunId,
            AgentEvalCase evalCase,
            PlanningResult planning,
            int repetition,
            String turnId,
            String traceId,
            long latencyMs,
            List<AgentEvalTraceSupport.TraceSpan> trace) {
        TaskPlan plan = planning.plan();
        AgentEvalCase.Expected expected = evalCase.expected();
        List<String> tools = plan.steps().stream()
                .map(TaskStep::toolName)
                .filter(tool -> tool != null && !tool.isBlank())
                .toList();
        List<String> violations = new ArrayList<>();
        if (plan.taskType() != expected.taskType()) {
            violations.add("task_type expected=" + expected.taskType()
                    + " actual=" + plan.taskType());
        }
        for (String required : expected.requiredTools()) {
            if (!tools.contains(required)) {
                violations.add("required_tool_missing=" + required);
            }
        }
        for (String forbidden : expected.forbiddenTools()) {
            if (tools.contains(forbidden)) {
                violations.add("forbidden_tool=" + forbidden);
            }
        }
        if (!isSubsequence(tools, expected.orderedTools())) {
            violations.add("tool_order expected=" + expected.orderedTools()
                    + " actual=" + tools);
        }
        return new LivePlanningEvalReport.Attempt(
                evalRunId, evalCase.caseId(), repetition, turnId, traceId,
                planning.source(), plan.taskType(), tools,
                signature(plan), violations.isEmpty(), violations, latencyMs, trace);
    }

    private static String signature(TaskPlan plan) {
        return plan.taskType() + "|" + plan.steps().stream()
                .map(step -> normalize(step.toolName()) + "<-"
                        + new java.util.TreeSet<>(step.dependsOn() != null
                        ? step.dependsOn() : List.of()))
                .toList();
    }

    private static String normalize(String value) {
        return value != null ? value.toLowerCase(Locale.ROOT) : "model";
    }

    private static boolean isSubsequence(List<String> actual, List<String> expected) {
        if (expected.isEmpty()) return true;
        int cursor = 0;
        for (String tool : actual) {
            if (expected.get(cursor).equals(tool) && ++cursor == expected.size()) {
                return true;
            }
        }
        return false;
    }

    private static double rate(int numerator, int denominator) {
        return denominator > 0 ? (double) numerator / denominator : 0.0;
    }

    private static ChatRequest request(AgentEvalCase evalCase) {
        AgentEvalCase.Input input = evalCase.input();
        return new ChatRequest(input.message(), input.chatId(), null, null,
                input.imageUrl(), input.mode(), input.referencePictureIds(),
                null, null, null, input.saveGeneratedToGallery());
    }

    private static List<String> loadSelectedIds() throws Exception {
        try (InputStream input = LivePlanningEvaluationIT.class.getClassLoader()
                .getResourceAsStream("agent-eval/v1/live-planning-case-ids.json")) {
            if (input == null) {
                throw new IllegalStateException("Live planning case selection not found");
            }
            return new ObjectMapper().readValue(input, new TypeReference<>() {});
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(OpenAiChatAutoConfiguration.class)
    static class Config {

        @Bean
        TaskPlanner taskPlanner() {
            return new TaskPlanner();
        }

        @Bean
        ToolCapabilityRegistry toolCapabilityRegistry() {
            return new ToolCapabilityRegistry();
        }

        @Bean
        TaskPlanValidator taskPlanValidator(ToolCapabilityRegistry capabilities) {
            return new TaskPlanValidator(capabilities);
        }

        @Bean
        TaskPlanRepair taskPlanRepair(TaskPlanValidator validator) {
            return new TaskPlanRepair(validator);
        }

        @Bean
        LlmTaskPlanner llmTaskPlanner(
                TaskPlanner rulePlanner,
                TaskPlanValidator validator,
                TaskPlanRepair repair,
                ChatModel chatModel) {
            return new LlmTaskPlanner(rulePlanner, validator, repair, chatModel);
        }

        @Bean(destroyMethod = "close")
        AgentEvalTraceSupport agentEvalTraceSupport() {
            return new AgentEvalTraceSupport();
        }

        @Bean
        io.micrometer.observation.ObservationRegistry observationRegistry(
                AgentEvalTraceSupport tracing) {
            return tracing.observationRegistry();
        }

        @Bean
        io.micrometer.core.instrument.MeterRegistry meterRegistry(
                AgentEvalTraceSupport tracing) {
            return tracing.meterRegistry();
        }

        @Bean
        Tracer tracer(AgentEvalTraceSupport tracing) {
            return tracing.tracer();
        }

        @Bean
        AgentTelemetry agentTelemetry(
                io.micrometer.observation.ObservationRegistry observationRegistry,
                io.micrometer.core.instrument.MeterRegistry meterRegistry,
                org.springframework.beans.factory.ObjectProvider<Tracer> tracerProvider) {
            return new AgentTelemetry(observationRegistry, meterRegistry, tracerProvider,
                    new AgentObservabilityProperties(true, false));
        }
    }
}
