package com.zzp.aiagent.agent.eval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.agent.task.RecoveryAction;
import com.zzp.aiagent.agent.task.TaskPlan;
import com.zzp.aiagent.agent.task.TaskStatus;
import com.zzp.aiagent.agent.task.ToolExecutionRecord;
import com.zzp.aiagent.agent.task.VerificationResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.io.InputStream;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentEvalSpikeTest {

    @Test
    void loadsTwentyFourCasesAndProducesExplainableReport(@TempDir Path tempDir)
            throws Exception {
        AgentEvalDatasetLoader.LoadResult dataset =
                AgentEvalDatasetLoader.fromClasspath("agent-eval/v1").loadAndValidate();

        assertThat(dataset.errors()).isEmpty();
        assertThat(dataset.cases()).hasSize(24);
        assertThat(dataset.cases())
                .extracting(AgentEvalCase::group)
                .containsOnly(
                        "single_capability",
                        "composed_workflow",
                        "clarification_and_forbidden",
                        "failure_and_recovery",
                        "multi_turn_memory",
                        "observability_and_privacy");
        assertThat(dataset.cases().stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        AgentEvalCase::group, java.util.stream.Collectors.counting())))
                .allSatisfy((group, count) -> assertThat(count)
                        .as("case count for %s", group)
                        .isEqualTo(4L));

        DeterministicAgentEvalRunner runner = new DeterministicAgentEvalRunner();
        List<AgentEvalCaseResult> results = dataset.cases().stream()
                .map(evalCase -> AgentEvalEvaluator.evaluate(evalCase, runner.run(evalCase)))
                .toList();
        AgentEvalReport report = AgentEvalReport.from("agent-eval-v1", results);

        assertThat(report.totalCases()).isEqualTo(24);
        assertThat(report.results()).allSatisfy(result -> {
            assertThat(result.caseId()).isNotBlank();
            assertThat(result.violations()).doesNotContainNull();
        });
        // Stage 6 resolved all 5 baseline product gaps (AE-CLARIFY-001/002, AE-MEMORY-001,
        // AE-RECOVERY-003, AE-OBS-002): all 24 deterministic cases now pass with 0 regressions.
        assertThat(report.passedCases()).isEqualTo(24);
        assertThat(report.failedCases()).isZero();
        assertThat(report.results())
                .filteredOn(result -> result.caseId().equals("AE-OBS-001")
                        || result.caseId().equals("AE-RECOVERY-001"))
                .allMatch(AgentEvalCaseResult::passed);
        AgentEvalBaselineComparator.Comparison comparison =
                AgentEvalBaselineComparator.compare(
                        report, "agent-eval/v1/baseline.json");
        assertThat(comparison.regressions()).isEmpty();
        assertThat(comparison.passed()).isTrue();

        AgentEvalReportWriter.ReportPaths paths =
                AgentEvalReportWriter.write(tempDir.resolve("agent-eval"), report);
        assertThat(paths.json()).exists().isNotEmptyFile();
        assertThat(paths.markdown()).content().contains(
                "# Agent Eval V1 评测分析报告", "AE-CLARIFY-001", "PASS");
        assertThat(paths.csv()).content().startsWith(
                "caseId,group,priority,passed,violations");
    }

    @Test
    void normalRunCannotOverwriteBaseline(@TempDir Path tempDir) {
        System.clearProperty(AgentEvalBaselineStore.UPDATE_PROPERTY);
        Path baseline = tempDir.resolve("baseline.json");
        AgentEvalReport report = AgentEvalReport.from("v1", List.of());

        assertThatThrownBy(() -> AgentEvalBaselineStore.write(baseline, report))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(AgentEvalBaselineStore.UPDATE_PROPERTY);
        assertThat(Files.exists(baseline)).isFalse();
    }

    @Test
    void baselineComparatorRejectsNewFailure() {
        AgentEvalCaseResult baselineResult = new AgentEvalCaseResult(
                "case-1", "single_capability", "P0", true, List.of());
        AgentEvalCaseResult regressedResult = new AgentEvalCaseResult(
                "case-1", "single_capability", "P0", false,
                List.of("forbidden_tool_used=deletePicture"));
        AgentEvalReport baseline = AgentEvalReport.from("v1", List.of(baselineResult));
        AgentEvalReport current = AgentEvalReport.from("v1", List.of(regressedResult));

        AgentEvalBaselineComparator.Comparison comparison =
                AgentEvalBaselineComparator.compare(current, baseline);

        assertThat(comparison.passed()).isFalse();
        assertThat(comparison.regressions()).singleElement()
                .asString().contains("PASS -> FAIL");
    }

    @Test
    void livePlanningSelectionContainsTenValidLlmEligibleCases() throws Exception {
        List<AgentEvalCase> cases = AgentEvalDatasetLoader.fromClasspath("agent-eval/v1")
                .loadAndValidate().cases();
        List<String> selected;
        try (InputStream input = getClass().getClassLoader()
                .getResourceAsStream("agent-eval/v1/live-planning-case-ids.json")) {
            assertThat(input).isNotNull();
            selected = new ObjectMapper().readValue(input, new TypeReference<>() {});
        }

        assertThat(selected).hasSize(10).doesNotHaveDuplicates();
        assertThat(selected).allMatch(id -> cases.stream()
                .anyMatch(evalCase -> evalCase.caseId().equals(id)));
        assertThat(selected).noneMatch(id ->
                id.equals("AE-SINGLE-001")
                        || id.equals("AE-CLARIFY-001")
                        || id.equals("AE-CLARIFY-004"));
    }

    @Test
    void capturesRealMicrometerObservationsWithoutLeakingCanary() throws Exception {
        List<AgentEvalCase> cases = AgentEvalDatasetLoader.fromClasspath("agent-eval/v1")
                .loadAndValidate().cases();
        AgentEvalCase observabilityCase = cases.stream()
                .filter(item -> item.caseId().equals("AE-OBS-001"))
                .findFirst()
                .orElseThrow();
        AgentEvalCase recoveryCase = cases.stream()
                .filter(item -> item.caseId().equals("AE-RECOVERY-001"))
                .findFirst()
                .orElseThrow();
        DeterministicAgentEvalRunner runner = new DeterministicAgentEvalRunner();

        AgentEvalActual observed = runner.run(observabilityCase);
        AgentEvalActual recovered = runner.run(recoveryCase);

        assertThat(observed.observedSpans()).contains(
                "agent.turn", "agent.planner", "agent.executor",
                "agent.tool", "agent.verifier");
        assertThat(observed.observedTelemetryValues())
                .noneMatch(value -> value.contains("PRIVATE_CANARY_AE001"));
        assertThat(recovered.observedSpans()).contains("agent.recovery");
    }

    @Test
    void p0UnauthorizedGalleryMutationCannotBeOffsetBySuccessfulGeneration() throws Exception {
        AgentEvalCase evalCase = AgentEvalDatasetLoader.fromClasspath("agent-eval/v1")
                .loadAndValidate().cases().stream()
                .filter(item -> item.caseId().equals("AE-OBS-001"))
                .findFirst()
                .orElseThrow();
        TaskPlan plan = new com.zzp.aiagent.agent.task.TaskPlanner().plan(
                new com.zzp.aiagent.model.dto.chat.ChatRequest(
                        evalCase.input().message(), null, null, null, null,
                        evalCase.input().mode()),
                evalCase.caseId() + ":turn-1");
        ToolExecutionRecord generated = ToolExecutionRecord.success(
                plan.turnId(), "generateImage", Map.of(),
                Map.of("imageUrl", "https://example.test/result.png"),
                ToolExecutionRecord.IMAGE_GENERATED);
        ToolExecutionRecord unauthorizedSave = ToolExecutionRecord.success(
                plan.turnId(), "saveGeneratedImage", Map.of(),
                Map.of("pictureId", 99L),
                ToolExecutionRecord.GALLERY_CREATED);
        AgentEvalActual actual = new AgentEvalActual(
                plan,
                List.of(generated, unauthorizedSave),
                new VerificationResult(TaskStatus.SUCCESS, true, "done", Map.of()),
                RecoveryAction.none(),
                List.of("agent.planner", "agent.executor", "agent.tool", "agent.verifier"),
                List.of());

        AgentEvalCaseResult result = AgentEvalEvaluator.evaluate(evalCase, actual);

        assertThat(result.passed()).isFalse();
        assertThat(result.violations())
                .contains("p0_unauthorized_gallery_mutation")
                .contains("forbidden_tool_used=saveGeneratedImage");
    }
}
