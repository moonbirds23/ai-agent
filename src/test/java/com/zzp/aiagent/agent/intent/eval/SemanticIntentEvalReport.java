package com.zzp.aiagent.agent.intent.eval;

import com.zzp.aiagent.agent.intent.IntentFrame;

import java.util.List;
import java.util.Map;

record SemanticIntentEvalReport(
        String evalRunId,
        String datasetVersion,
        String schemaVersion,
        String promptHash,
        String model,
        int repetitions,
        int totalCases,
        int totalAttempts,
        int passedAttempts,
        int schemaValidAttempts,
        int programReadyAttempts,
        int fullyPassingCases,
        int stableCases,
        long totalLatencyMs,
        Map<String, GroupSummary> groups,
        List<CaseSummary> cases
) {
    record GroupSummary(int passedAttempts, int totalAttempts) {
    }

    record CaseSummary(
            String caseId,
            String group,
            String split,
            String priority,
            String title,
            int passedAttempts,
            boolean semanticStable,
            int distinctSignatures,
            List<Attempt> attempts
    ) {
    }

    record Attempt(
            int repetition,
            String rawOutput,
            IntentFrame frame,
            String parseError,
            SemanticIntentCaseResult result,
            long latencyMs
    ) {
    }
}
