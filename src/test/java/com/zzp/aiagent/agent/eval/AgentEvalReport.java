package com.zzp.aiagent.agent.eval;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public record AgentEvalReport(
        String datasetVersion,
        int totalCases,
        int passedCases,
        int failedCases,
        Map<String, Long> failuresByGroup,
        List<AgentEvalCaseResult> results
) {
    public static AgentEvalReport from(String datasetVersion, List<AgentEvalCaseResult> results) {
        int passed = (int) results.stream().filter(AgentEvalCaseResult::passed).count();
        Map<String, Long> failuresByGroup = results.stream()
                .filter(result -> !result.passed())
                .collect(Collectors.groupingBy(
                        AgentEvalCaseResult::group,
                        java.util.LinkedHashMap::new,
                        Collectors.counting()));
        return new AgentEvalReport(datasetVersion, results.size(), passed,
                results.size() - passed, Map.copyOf(failuresByGroup), List.copyOf(results));
    }
}
