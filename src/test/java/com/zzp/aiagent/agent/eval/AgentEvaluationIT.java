package com.zzp.aiagent.agent.eval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Explicit offline evaluation entry point. It reports known product gaps and
 * therefore does not fail merely because a case is scored as failed.
 */
@EnabledIfSystemProperty(named = "agent.eval.enabled", matches = "true")
class AgentEvaluationIT {

    @Test
    void runDeterministicEvaluation() throws Exception {
        AgentEvalDatasetLoader.LoadResult dataset =
                AgentEvalDatasetLoader.fromClasspath("agent-eval/v1").loadAndValidate();
        assertThat(dataset.errors()).isEmpty();

        DeterministicAgentEvalRunner runner = new DeterministicAgentEvalRunner();
        List<AgentEvalCaseResult> results = dataset.cases().stream()
                .map(evalCase -> AgentEvalEvaluator.evaluate(evalCase, runner.run(evalCase)))
                .toList();
        AgentEvalReport report = AgentEvalReport.from("agent-eval-v1", results);

        String timestamp = LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path output = Path.of("target", "agent-eval", timestamp);
        AgentEvalReportWriter.ReportPaths paths =
                AgentEvalReportWriter.write(output, report);
        if (Boolean.parseBoolean(System.getProperty(
                AgentEvalBaselineStore.UPDATE_PROPERTY, "false"))) {
            Path baseline = Path.of("src", "test", "resources",
                    "agent-eval", "v1", "baseline.json");
            AgentEvalBaselineStore.write(baseline, report);
            System.out.println("[AgentEval] baseline=" + baseline.toAbsolutePath());
        }

        System.out.printf("[AgentEval] passed=%d failed=%d total=%d%n",
                report.passedCases(), report.failedCases(), report.totalCases());
        report.results().stream()
                .filter(result -> !result.passed())
                .forEach(result -> System.out.printf(
                        "[AgentEval] FAIL %s %s%n",
                        result.caseId(), result.violations()));
        System.out.println("[AgentEval] report=" + paths.markdown().toAbsolutePath());
    }
}
