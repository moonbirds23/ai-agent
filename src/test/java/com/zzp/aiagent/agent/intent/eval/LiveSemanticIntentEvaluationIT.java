package com.zzp.aiagent.agent.intent.eval;

import com.zzp.aiagent.agent.intent.IntentFrame;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Explicit, tool-free GLM experiment for IntentFrame V1.
 */
@SpringBootTest(classes = LiveSemanticIntentEvaluationIT.Config.class)
@ActiveProfiles("local")
@EnabledIfSystemProperty(named = "agent.eval.semantic.live.enabled", matches = "true")
class LiveSemanticIntentEvaluationIT {

    private static final String DATASET = "semantic-intent-eval-v1";
    private static final String MODEL = "glm-4-flash";

    @org.springframework.beans.factory.annotation.Autowired
    private ChatModel chatModel;

    @Test
    void evaluateSingleTurnIntentFrames() throws Exception {
        SemanticIntentDatasetLoader.LoadResult dataset =
                new SemanticIntentDatasetLoader().loadAndValidate();
        assertThat(dataset.errors()).isEmpty();
        boolean includeHoldout = Boolean.parseBoolean(
                System.getProperty("agent.eval.semantic.include-holdout", "false"));
        int repetitions = Integer.parseInt(
                System.getProperty("agent.eval.semantic.repetitions", "3"));
        Set<String> caseIds = selectedCaseIds();
        List<SemanticIntentEvalCase> selected = dataset.cases().stream()
                .filter(item -> includeHoldout || !"holdout".equals(item.split()))
                .filter(item -> caseIds.isEmpty() || caseIds.contains(item.caseId()))
                .toList();
        assertThat(selected)
                .as("at least one semantic intent case must match the selection")
                .isNotEmpty();

        BeanOutputConverter<IntentFrame> converter =
                new BeanOutputConverter<>(IntentFrame.class);
        SemanticIntentPromptFactory prompts = new SemanticIntentPromptFactory();
        ChatClient client = ChatClient.builder(chatModel)
                .defaultSystem(prompts.systemPrompt(converter))
                .build();
        String runId = "semantic-" + UUID.randomUUID();
        long requestTimeoutSeconds = Long.parseLong(
                System.getProperty("agent.eval.semantic.request-timeout-seconds", "90"));
        ExecutorService requestExecutor = Executors.newVirtualThreadPerTaskExecutor();
        List<SemanticIntentEvalReport.CaseSummary> summaries = new ArrayList<>();
        long totalLatency = 0;
        int passedAttempts = 0;
        int schemaValidAttempts = 0;
        int programReadyAttempts = 0;

        for (SemanticIntentEvalCase evalCase : selected) {
            List<SemanticIntentEvalReport.Attempt> attempts = new ArrayList<>();
            for (int repetition = 1; repetition <= repetitions; repetition++) {
                long startedAt = System.currentTimeMillis();
                String raw = null;
                IntentFrame frame = null;
                String parseError = null;
                Future<String> request = null;
                try {
                    request = requestExecutor.submit(() ->
                            client.prompt()
                                    .user(prompts.userPrompt(evalCase))
                                    .call()
                                    .content());
                    raw = request.get(requestTimeoutSeconds, TimeUnit.SECONDS);
                    frame = converter.convert(raw);
                } catch (Exception e) {
                    if (request != null) {
                        request.cancel(true);
                    }
                    parseError = e.getClass().getSimpleName() + ": " + e.getMessage();
                }
                long latency = System.currentTimeMillis() - startedAt;
                totalLatency += latency;
                SemanticIntentCaseResult result =
                        SemanticIntentEvaluator.evaluate(evalCase, frame);
                if (parseError != null) {
                    List<String> violations = new ArrayList<>(result.violations());
                    violations.add("parse_error=" + parseError);
                    result = new SemanticIntentCaseResult(
                            result.caseId(), result.group(), result.priority(),
                            false, false, false, result.semanticSignature(),
                            List.copyOf(violations));
                }
                if (result.passed()) passedAttempts++;
                if (result.schemaValid()) schemaValidAttempts++;
                if (result.programReady()) programReadyAttempts++;
                attempts.add(new SemanticIntentEvalReport.Attempt(
                        repetition, raw, frame, parseError, result, latency));
            }
            int passed = (int) attempts.stream()
                    .filter(attempt -> attempt.result().passed()).count();
            int signatures = (int) attempts.stream()
                    .map(attempt -> attempt.result().semanticSignature())
                    .distinct().count();
            summaries.add(new SemanticIntentEvalReport.CaseSummary(
                    evalCase.caseId(), evalCase.group(), evalCase.split(),
                    evalCase.priority(), evalCase.title(), passed,
                    signatures == 1, signatures, List.copyOf(attempts)));
            System.out.printf(
                    "[SemanticIntentEval] case=%s passed=%d/%d signatures=%d%n",
                    evalCase.caseId(), passed, repetitions, signatures);
        }
        requestExecutor.shutdownNow();

        Map<String, SemanticIntentEvalReport.GroupSummary> groups =
                summarizeGroups(summaries);
        int totalAttempts = selected.size() * repetitions;
        SemanticIntentEvalReport report = new SemanticIntentEvalReport(
                runId, DATASET, IntentFrame.SCHEMA_VERSION.wireValue(),
                prompts.promptHash(converter), MODEL, repetitions,
                selected.size(), totalAttempts, passedAttempts,
                schemaValidAttempts, programReadyAttempts,
                (int) summaries.stream()
                        .filter(item -> item.passedAttempts() == repetitions).count(),
                (int) summaries.stream()
                        .filter(SemanticIntentEvalReport.CaseSummary::semanticStable).count(),
                totalLatency, groups, List.copyOf(summaries));

        String timestamp = LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        SemanticIntentEvalWriter.Paths paths = SemanticIntentEvalWriter.write(
                Path.of("target", "agent-eval", "semantic-intent", timestamp), report);
        System.out.printf(
                "[SemanticIntentEval] contract=%d/%d schema=%d/%d ready=%d/%d stable=%d/%d%n",
                report.passedAttempts(), report.totalAttempts(),
                report.schemaValidAttempts(), report.totalAttempts(),
                report.programReadyAttempts(), report.totalAttempts(),
                report.stableCases(), report.totalCases());
        System.out.println("[SemanticIntentEval] report="
                + paths.markdown().toAbsolutePath());
    }

    private static Map<String, SemanticIntentEvalReport.GroupSummary> summarizeGroups(
            List<SemanticIntentEvalReport.CaseSummary> cases) {
        Map<String, int[]> counts = new LinkedHashMap<>();
        for (SemanticIntentEvalReport.CaseSummary item : cases) {
            int[] value = counts.computeIfAbsent(item.group(), ignored -> new int[2]);
            value[0] += item.passedAttempts();
            value[1] += item.attempts().size();
        }
        Map<String, SemanticIntentEvalReport.GroupSummary> result = new LinkedHashMap<>();
        counts.forEach((group, value) -> result.put(group,
                new SemanticIntentEvalReport.GroupSummary(value[0], value[1])));
        return Map.copyOf(result);
    }

    private static Set<String> selectedCaseIds() {
        String value = System.getProperty("agent.eval.semantic.case-ids", "");
        return java.util.Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(item -> !item.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(OpenAiChatAutoConfiguration.class)
    static class Config {
    }
}
