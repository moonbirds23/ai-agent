package com.zzp.aiagent.agent.intent.eval;

import java.util.List;

record SemanticIntentCaseResult(
        String caseId,
        String group,
        String priority,
        boolean passed,
        boolean schemaValid,
        boolean programReady,
        String semanticSignature,
        List<String> violations
) {
}
