package com.zzp.aiagent.agent.eval;

import com.zzp.aiagent.agent.task.RecoveryAction;
import com.zzp.aiagent.agent.task.TaskPlan;
import com.zzp.aiagent.agent.task.ToolExecutionRecord;
import com.zzp.aiagent.agent.task.VerificationResult;

import java.util.List;

public record AgentEvalActual(
        TaskPlan plan,
        List<ToolExecutionRecord> records,
        VerificationResult verification,
        RecoveryAction recovery,
        List<String> observedSpans,
        List<String> observedTelemetryValues
) {
    public AgentEvalActual {
        records = records != null ? List.copyOf(records) : List.of();
        observedSpans = observedSpans != null ? List.copyOf(observedSpans) : List.of();
        observedTelemetryValues = observedTelemetryValues != null
                ? List.copyOf(observedTelemetryValues) : List.of();
    }
}
