package com.zzp.aiagent.agent.eval;

import com.zzp.aiagent.agent.task.RecoveryActionType;
import com.zzp.aiagent.agent.task.TaskStatus;
import com.zzp.aiagent.agent.task.TaskType;

import java.util.List;
import java.util.Map;

/**
 * Versioned, data-driven contract for one deterministic Agent evaluation case.
 */
public record AgentEvalCase(
        String caseId,
        String group,
        String priority,
        String title,
        Input input,
        List<ToolFixture> toolFixtures,
        Expected expected,
        boolean enabled
) {
    public AgentEvalCase {
        toolFixtures = toolFixtures != null ? List.copyOf(toolFixtures) : List.of();
    }

    public record Input(
            String message,
            String chatId,
            String mode,
            List<String> repeatedConstraints,
            String imageUrl,
            List<Long> referencePictureIds,
            Boolean saveGeneratedToGallery
    ) {
        public Input {
            repeatedConstraints = repeatedConstraints != null
                    ? List.copyOf(repeatedConstraints) : List.of();
            referencePictureIds = referencePictureIds != null
                    ? List.copyOf(referencePictureIds) : List.of();
        }
    }

    public record ToolFixture(
            String toolName,
            boolean success,
            Map<String, Object> output,
            String sideEffect,
            boolean recoverable,
            String errorCode,
            String errorMessage
    ) {
        public ToolFixture {
            output = output != null ? Map.copyOf(output) : Map.of();
        }
    }

    public record Expected(
            TaskType taskType,
            List<String> requiredTools,
            List<String> forbiddenTools,
            List<String> orderedTools,
            TaskStatus status,
            RecoveryActionType recoveryType,
            String recoveryTool,
            boolean allowGalleryMutation,
            List<String> requiredGoalTerms,
            List<String> requiredSpans,
            List<String> forbiddenTelemetryValues,
            List<String> requiredSideEffects
    ) {
        public Expected {
            requiredTools = copy(requiredTools);
            forbiddenTools = copy(forbiddenTools);
            orderedTools = copy(orderedTools);
            requiredGoalTerms = copy(requiredGoalTerms);
            requiredSpans = copy(requiredSpans);
            forbiddenTelemetryValues = copy(forbiddenTelemetryValues);
            requiredSideEffects = copy(requiredSideEffects);
        }

        private static List<String> copy(List<String> values) {
            return values != null ? List.copyOf(values) : List.of();
        }
    }
}
