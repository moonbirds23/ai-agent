package com.zzp.aiagent.agent.eval;

import com.zzp.aiagent.agent.task.RecoveryAction;
import com.zzp.aiagent.agent.task.RecoveryPolicy;
import com.zzp.aiagent.agent.task.TaskPlan;
import com.zzp.aiagent.agent.task.TaskPlanner;
import com.zzp.aiagent.agent.task.TaskVerifier;
import com.zzp.aiagent.agent.task.ToolExecutionRecord;
import com.zzp.aiagent.agent.task.VerificationResult;
import com.zzp.aiagent.model.dto.chat.ChatRequest;
import com.zzp.aiagent.observability.AgentObservabilityProperties;
import com.zzp.aiagent.observability.AgentObservationKeys;
import com.zzp.aiagent.observability.AgentObservationNames;
import com.zzp.aiagent.observability.AgentTelemetry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.tck.TestObservationRegistry;
import io.micrometer.tracing.Tracer;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.List;
import java.util.Map;

/**
 * Offline Spike runner: production planner/verifier/recovery with deterministic tools.
 */
public final class DeterministicAgentEvalRunner {

    private final TaskPlanner planner = new TaskPlanner();
    private final RecoveryPolicy recoveryPolicy = new RecoveryPolicy();

    public AgentEvalActual run(AgentEvalCase evalCase) {
        TestObservationRegistry registry = TestObservationRegistry.create();
        AgentEvalObservationCollector collector = new AgentEvalObservationCollector();
        registry.observationConfig().observationHandler(collector);
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        AgentTelemetry telemetry = new AgentTelemetry(
                registry,
                new SimpleMeterRegistry(),
                beans.getBeanProvider(Tracer.class),
                new AgentObservabilityProperties(true, false));

        AgentEvalCase.Input input = evalCase.input();
        String turnId = evalCase.caseId() + ":turn-1";
        ChatRequest request = new ChatRequest(
                input.message(),
                input.chatId(),
                null,
                null,
                input.imageUrl(),
                input.mode(),
                input.referencePictureIds(),
                null,
                null,
                null,
                input.saveGeneratedToGallery());
        TaskPlan plan;
        List<ToolExecutionRecord> records;
        VerificationResult verification;
        RecoveryAction recovery;

        try (AgentTelemetry.AgentObservation turn = telemetry.start(AgentObservationNames.TURN)
                .highCardinality(AgentObservationKeys.High.CHAT_ID, input.chatId())
                .highCardinality(AgentObservationKeys.High.TURN_ID, turnId);
             Observation.Scope ignored = turn.openScope()) {
            try (AgentTelemetry.AgentObservation observation =
                         telemetry.start(AgentObservationNames.PLANNER)) {
                plan = planner.plan(request, turnId);
                observation.lowCardinality(
                        AgentObservationKeys.Low.TASK_TYPE, plan.taskType());
            }

            records = createRecords(turnId, evalCase.toolFixtures(), telemetry);

            try (AgentTelemetry.AgentObservation observation =
                         telemetry.start(AgentObservationNames.VERIFIER)) {
                verification = TaskVerifier.verify(plan, records);
                observation.lowCardinality(
                        AgentObservationKeys.Low.VERIFICATION_STATUS, verification.status());
            }

            recovery = recoveryPolicy.decide(plan, verification, records);
            if (recovery.type() != com.zzp.aiagent.agent.task.RecoveryActionType.NONE) {
                try (AgentTelemetry.AgentObservation observation =
                             telemetry.start(AgentObservationNames.RECOVERY)) {
                    observation.lowCardinality(
                            AgentObservationKeys.Low.RECOVERY_TYPE, recovery.type());
                }
            }
        }
        return new AgentEvalActual(plan, records, verification, recovery,
                collector.names(), collector.telemetryValues());
    }

    private static List<ToolExecutionRecord> createRecords(
            String turnId,
            List<AgentEvalCase.ToolFixture> fixtures,
            AgentTelemetry telemetry) {
        List<ToolExecutionRecord> records = new java.util.ArrayList<>();
        long startedAt = 1_000L;
        try (AgentTelemetry.AgentObservation executor =
                     telemetry.start(AgentObservationNames.EXECUTOR)) {
            for (AgentEvalCase.ToolFixture fixture : fixtures) {
                try (AgentTelemetry.AgentObservation tool =
                             telemetry.start(AgentObservationNames.TOOL)
                                     .lowCardinality(AgentObservationKeys.Low.TOOL_NAME,
                                             fixture.toolName())
                                     .lowCardinality(AgentObservationKeys.Low.OUTCOME,
                                             fixture.success() ? "success" : "error")) {
                    if (fixture.success()) {
                        records.add(ToolExecutionRecord.success(
                                turnId, fixture.toolName(), Map.of(), fixture.output(),
                                fixture.sideEffect(), startedAt, startedAt + 10));
                    } else {
                        records.add(ToolExecutionRecord.failure(
                                turnId, fixture.toolName(), Map.of(), fixture.errorCode(),
                                fixture.errorMessage(), fixture.recoverable(), null,
                                startedAt, startedAt + 10));
                    }
                }
                startedAt += 20;
            }
        }
        return List.copyOf(records);
    }
}
