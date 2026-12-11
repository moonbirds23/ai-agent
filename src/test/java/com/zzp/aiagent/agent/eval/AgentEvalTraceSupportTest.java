package com.zzp.aiagent.agent.eval;

import com.zzp.aiagent.observability.AgentObservationKeys;
import com.zzp.aiagent.observability.AgentObservationNames;
import com.zzp.aiagent.observability.AgentObservabilityProperties;
import com.zzp.aiagent.observability.AgentTelemetry;
import io.micrometer.observation.Observation;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AgentEvalTraceSupportTest {

    @Test
    void correlatesRootAndChildWithoutLeakingAcrossAttempts() {
        try (AgentEvalTraceSupport support = new AgentEvalTraceSupport()) {
            AgentTelemetry telemetry = telemetry(support);
            String first = runAttempt(telemetry, "run-1", "AE-1", 1, "turn-1");
            String second = runAttempt(telemetry, "run-1", "AE-1", 2, "turn-2");

            assertThat(first).isNotBlank().isNotEqualTo(second);
            assertTrace(support.spans(first), first, "run-1", "AE-1", "1", "turn-1");
            assertTrace(support.spans(second), second, "run-1", "AE-1", "2", "turn-2");
        }
    }

    private static String runAttempt(AgentTelemetry telemetry, String runId,
                                     String caseId, int attempt, String turnId) {
        try (AgentTelemetry.AgentObservation root =
                     telemetry.start(AgentObservationNames.EVAL_ATTEMPT)
                             .highCardinality(AgentObservationKeys.High.EVAL_RUN_ID, runId)
                             .highCardinality(AgentObservationKeys.High.EVAL_CASE_ID, caseId)
                             .highCardinality(AgentObservationKeys.High.EVAL_ATTEMPT, attempt)
                             .highCardinality(AgentObservationKeys.High.TURN_ID, turnId);
             Observation.Scope ignored = root.openScope()) {
            String traceId = telemetry.currentTraceId();
            try (AgentTelemetry.AgentObservation child =
                         telemetry.start(AgentObservationNames.PLANNER);
                 Observation.Scope childScope = child.openScope()) {
                assertThat(telemetry.currentTraceId()).isEqualTo(traceId);
            }
            return traceId;
        }
    }

    private static void assertTrace(List<AgentEvalTraceSupport.TraceSpan> spans,
                                    String traceId, String runId, String caseId,
                                    String attempt, String turnId) {
        assertThat(spans).hasSize(2).allMatch(span -> span.traceId().equals(traceId));
        AgentEvalTraceSupport.TraceSpan root = spans.stream()
                .filter(span -> span.name().equals(AgentObservationNames.EVAL_ATTEMPT))
                .findFirst().orElseThrow();
        AgentEvalTraceSupport.TraceSpan child = spans.stream()
                .filter(span -> span.name().equals(AgentObservationNames.PLANNER))
                .findFirst().orElseThrow();
        assertThat(root.parentSpanId()).isEqualTo("0000000000000000");
        assertThat(child.parentSpanId()).isEqualTo(root.spanId());
        assertThat(root.attributes())
                .containsEntry(AgentObservationKeys.High.EVAL_RUN_ID, runId)
                .containsEntry(AgentObservationKeys.High.EVAL_CASE_ID, caseId)
                .containsEntry(AgentObservationKeys.High.EVAL_ATTEMPT, attempt)
                .containsEntry(AgentObservationKeys.High.TURN_ID, turnId);
    }

    private static AgentTelemetry telemetry(AgentEvalTraceSupport support) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("tracer", support.tracer());
        return new AgentTelemetry(support.observationRegistry(), support.meterRegistry(),
                beans.getBeanProvider(Tracer.class),
                new AgentObservabilityProperties(true, false));
    }
}
