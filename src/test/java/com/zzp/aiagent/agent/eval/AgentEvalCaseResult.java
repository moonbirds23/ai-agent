package com.zzp.aiagent.agent.eval;

import java.util.List;

public record AgentEvalCaseResult(
        String caseId,
        String group,
        String priority,
        boolean passed,
        List<String> violations
) {
    public AgentEvalCaseResult {
        violations = violations != null ? List.copyOf(violations) : List.of();
    }
}
