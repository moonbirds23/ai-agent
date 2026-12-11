package com.zzp.aiagent.agent.eval;

import com.zzp.aiagent.agent.task.PlanSource;
import com.zzp.aiagent.agent.task.TaskType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AgentEvalAnalysisReportTest {

    @TempDir
    Path temp;

    @Test
    void deterministicReportContainsRequiredSectionsChartAndFailureChain() throws Exception {
        AgentEvalReport report = AgentEvalReport.from("v1", List.of(
                new AgentEvalCaseResult("AE-P0", "clarification_and_forbidden",
                        "P0", false, List.of("forbidden_tool=saveToGallery"))));

        AgentEvalReportWriter.ReportPaths paths = AgentEvalReportWriter.write(temp, report);

        String markdown = Files.readString(paths.markdown());
        assertThat(markdown)
                .contains("# Agent Eval V1 评测分析报告")
                .contains("## 1. 执行结论")
                .contains("## 9. 后续动作")
                .contains("## 附录")
                .contains("发布阻断")
                .contains("result-summary.svg");
        assertThat(paths.chart()).exists();
    }

    @Test
    void liveReportLinksSevereFailureToTraceChain() throws Exception {
        AgentEvalTraceSupport.TraceSpan root = new AgentEvalTraceSupport.TraceSpan(
                "agent.eval.attempt", "trace-1", "root", "0000000000000000",
                20, java.util.Map.of());
        LivePlanningEvalReport.Attempt attempt = new LivePlanningEvalReport.Attempt(
                "run-1", "AE-LIVE", 1, "turn-1", "trace-1",
                PlanSource.REPAIRED, TaskType.CREATIVE_WORKFLOW,
                List.of("searchGallery"), "signature", false,
                List.of("forbidden_tool=searchGallery"), 21, List.of(root));
        LivePlanningEvalReport report = new LivePlanningEvalReport(
                "run-1", "v1", "glm-test", 1, 1, 1, 0, 0,
                0, 0, 1, 1, 21,
                List.of(new LivePlanningEvalReport.CaseSummary(
                        "AE-LIVE", "clarification_and_forbidden",
                        0, 0, true, 1, List.of(attempt))));

        LivePlanningEvalWriter.Paths paths = LivePlanningEvalWriter.write(temp, report);

        String markdown = Files.readString(paths.markdown());
        assertThat(markdown)
                .contains("严重错误链路")
                .contains("traceId：`trace-1`")
                .contains("agent.eval.attempt(20ms)")
                .contains("forbidden_tool=searchGallery")
                .contains("live-result-summary.svg");
        assertThat(paths.chart()).exists();
    }
}
