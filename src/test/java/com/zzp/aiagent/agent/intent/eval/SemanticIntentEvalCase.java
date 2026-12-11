package com.zzp.aiagent.agent.intent.eval;

import com.zzp.aiagent.agent.intent.IntentFrame;

import java.util.List;

public record SemanticIntentEvalCase(
        String caseId,
        String group,
        String split,
        String priority,
        String title,
        Input input,
        Expected expected,
        boolean enabled
) {
    public record Input(RequestFields requestFields, String currentMessage) {
    }

    public record RequestFields(
            String mode,
            Boolean generationMode,
            boolean hasUploadedImage,
            boolean imageUrlPresent,
            List<Long> referencePictureIds,
            String referenceMode,
            String styleTemplateCode,
            Boolean saveGeneratedToGallery
    ) {
        public RequestFields {
            referencePictureIds = referencePictureIds != null
                    ? List.copyOf(referencePictureIds) : List.of();
        }
    }

    public record Expected(
            IntentFrame.InteractionType interactionType,
            IntentFrame.PrimaryGoal primaryGoal,
            List<IntentFrame.OperationType> requiredOperations,
            List<IntentFrame.OperationType> forbiddenOperations,
            List<IntentFrame.OperationType> mentionedOnlyOperations,
            List<IntentFrame.OperationType> absentOperations,
            List<IntentFrame.OperationType> orderedOperations,
            List<ExpectedConstraint> requiredConstraints,
            List<ExpectedTarget> requiredTargets,
            List<ExpectedReference> requiredReferences,
            boolean needsClarification,
            IntentFrame.ClarificationReason clarificationReason
    ) {
        public Expected {
            requiredOperations = copy(requiredOperations);
            forbiddenOperations = copy(forbiddenOperations);
            mentionedOnlyOperations = copy(mentionedOnlyOperations);
            absentOperations = copy(absentOperations);
            orderedOperations = copy(orderedOperations);
            requiredConstraints = copy(requiredConstraints);
            requiredTargets = copy(requiredTargets);
            requiredReferences = copy(requiredReferences);
        }
    }

    public record ExpectedConstraint(
            IntentFrame.ConstraintType type,
            IntentFrame.ConstraintDirective directive,
            String valueContains
    ) {
    }

    public record ExpectedTarget(
            IntentFrame.OperationType operation,
            IntentFrame.TargetType targetType,
            List<Long> pictureIds
    ) {
        public ExpectedTarget {
            pictureIds = pictureIds != null ? List.copyOf(pictureIds) : List.of();
        }
    }

    public record ExpectedReference(
            IntentFrame.ReferenceSource source,
            IntentFrame.ReferenceMode mode,
            List<Long> pictureIds
    ) {
        public ExpectedReference {
            pictureIds = pictureIds != null ? List.copyOf(pictureIds) : List.of();
        }
    }

    private static <T> List<T> copy(List<T> values) {
        return values != null ? List.copyOf(values) : List.of();
    }
}
