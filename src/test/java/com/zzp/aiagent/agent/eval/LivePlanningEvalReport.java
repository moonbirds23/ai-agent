package com.zzp.aiagent.agent.eval;

import com.zzp.aiagent.agent.task.PlanSource;
import com.zzp.aiagent.agent.task.TaskType;

import java.util.List;

public record LivePlanningEvalReport(
        String evalRunId,
        String datasetVersion,
        String model,
        int repetitions,
        int totalCases,
        int totalAttempts,
        int passedAttempts,
        double contractPassRate,
        int fullyPassingCases,
        double fullyPassingCaseRate,
        int exactStableCases,
        double exactPlanStabilityRate,
        long totalLatencyMs,
        List<CaseSummary> cases
) {
    public record Attempt(
            String evalRunId,
            String caseId,
            int repetition,
            String turnId,
            String traceId,
            PlanSource source,
            TaskType taskType,
            List<String> tools,
            String planSignature,
            boolean passed,
            List<String> violations,
            long latencyMs,
            List<AgentEvalTraceSupport.TraceSpan> trace
    ) {
        public Attempt {
            tools = tools != null ? List.copyOf(tools) : List.of();
            violations = violations != null ? List.copyOf(violations) : List.of();
            trace = trace != null ? List.copyOf(trace) : List.of();
        }
    }

    public record CaseSummary(
            String caseId,
            String group,
            int passedAttempts,
            double contractPassRate,
            boolean exactPlanStable,
            int distinctPlanSignatures,
            List<Attempt> attempts
    ) {
        public CaseSummary {
            attempts = List.copyOf(attempts);
        }
    }
}
