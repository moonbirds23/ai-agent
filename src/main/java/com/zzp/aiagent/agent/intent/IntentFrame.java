package com.zzp.aiagent.agent.intent;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * Model-independent semantic representation of one user turn.
 *
 * <p>The frame deliberately describes business intent rather than concrete
 * tool names. A later compiler can map validated operations to executable
 * tools without asking the language model to make authorization decisions.</p>
 */
public record IntentFrame(
        @JsonProperty(required = true) SchemaVersion schemaVersion,
        @JsonProperty(required = true) InteractionType interactionType,
        @JsonProperty(required = true) PrimaryGoal primaryGoal,
        @JsonProperty(required = true) List<IntentOperation> operations,
        @JsonProperty(required = true) List<IntentConstraint> constraints,
        @JsonProperty(required = true) List<ReferenceBinding> references,
        @JsonProperty(required = true) ClarificationDecision clarification
) {

    public static final SchemaVersion SCHEMA_VERSION = SchemaVersion.INTENT_FRAME_V1;

    public enum SchemaVersion {
        INTENT_FRAME_V1;

        public String wireValue() {
            return "intent-frame-v1";
        }
    }

    public IntentFrame {
        operations = operations != null ? List.copyOf(operations) : List.of();
        constraints = constraints != null ? List.copyOf(constraints) : List.of();
        references = references != null ? List.copyOf(references) : List.of();
        clarification = clarification != null
                ? clarification
                : new ClarificationDecision(false, ClarificationReason.NONE, List.of(), null);
    }

    public enum InteractionType {
        ACTION_REQUEST,
        INFORMATION_REQUEST,
        CAPABILITY_INQUIRY,
        SOCIAL_CHAT,
        AMBIGUOUS
    }

    public enum PrimaryGoal {
        CHAT_RESPONSE,
        IMAGE_GENERATION,
        IMAGE_ANALYSIS,
        IMAGE_SEARCH,
        REFERENCE_COLLECTION,
        GALLERY_MANAGEMENT,
        STYLE_DISCOVERY,
        WEB_RESEARCH,
        CLARIFICATION
    }

    public enum OperationType {
        SEARCH_GALLERY,
        READ_GALLERY_PICTURE,
        ANALYZE_IMAGE,
        SEARCH_WEB_IMAGES,
        IMPORT_WEB_IMAGE,
        GENERATE_IMAGE,
        SAVE_GENERATED_IMAGE,
        LIST_STYLE_TEMPLATES,
        FAVORITE_PICTURE,
        UNFAVORITE_PICTURE,
        UPDATE_PICTURE_METADATA,
        DELETE_PICTURE,
        SEARCH_WEB,
        FETCH_WEB_PAGE
    }

    public enum OperationDirective {
        REQUIRED,
        OPTIONAL,
        FORBIDDEN,
        MENTIONED_ONLY
    }

    public enum TargetType {
        CURRENT_UPLOADED_IMAGE,
        GENERATED_IMAGE,
        GALLERY_PICTURE,
        WEB_IMAGE,
        STYLE_TEMPLATE,
        WEB_PAGE,
        UNSPECIFIED
    }

    public enum ConstraintType {
        SUBJECT,
        STYLE,
        COLOR,
        COMPOSITION,
        LIGHTING,
        MOOD,
        ORIENTATION,
        DIMENSIONS,
        QUANTITY,
        TEXT_CONTENT,
        EXCLUDED_CONTENT,
        SEARCH_SOURCE,
        OTHER
    }

    public enum ConstraintDirective {
        REQUIRED,
        PREFERRED,
        FORBIDDEN
    }

    public enum ReferenceSource {
        CURRENT_UPLOADED_IMAGE,
        GALLERY_PICTURE,
        WEB_IMAGE,
        PRIOR_CONTEXT
    }

    public enum ReferenceMode {
        OVERALL,
        STYLE,
        COLOR,
        COMPOSITION,
        UNSPECIFIED
    }

    public enum EvidenceSource {
        CURRENT_MESSAGE,
        REQUEST_FIELD
    }

    public enum ClarificationReason {
        NONE,
        MISSING_IMAGE,
        MISSING_TARGET,
        MISSING_CONTEXT,
        CONFLICTING_INSTRUCTIONS,
        AMBIGUOUS_GOAL,
        UNSUPPORTED_REQUEST
    }

    public record IntentOperation(
            @JsonProperty(required = true) String operationId,
            @JsonProperty(required = true) OperationType type,
            @JsonProperty(required = true) OperationDirective directive,
            @JsonProperty(required = true) Integer sequence,
            @JsonProperty(required = true) List<String> usesResultsFrom,
            OperationTarget target,
            String query,
            @JsonProperty(required = true) List<Evidence> evidence
    ) {
        public IntentOperation {
            usesResultsFrom = usesResultsFrom != null ? List.copyOf(usesResultsFrom) : List.of();
            evidence = evidence != null ? List.copyOf(evidence) : List.of();
        }
    }

    public record OperationTarget(
            @JsonProperty(required = true) TargetType type,
            @JsonProperty(required = true) List<Long> pictureIds,
            String url,
            String description
    ) {
        public OperationTarget {
            pictureIds = pictureIds != null ? List.copyOf(pictureIds) : List.of();
        }
    }

    public record IntentConstraint(
            @JsonProperty(required = true) ConstraintType type,
            @JsonProperty(required = true) ConstraintDirective directive,
            @JsonProperty(required = true) String value,
            @JsonProperty(required = true) List<Evidence> evidence
    ) {
        public IntentConstraint {
            evidence = evidence != null ? List.copyOf(evidence) : List.of();
        }
    }

    public record ReferenceBinding(
            @JsonProperty(required = true) ReferenceSource source,
            @JsonProperty(required = true) List<Long> pictureIds,
            String url,
            @JsonProperty(required = true) ReferenceMode mode,
            @JsonProperty(required = true) OperationDirective directive,
            @JsonProperty(required = true) List<Evidence> evidence
    ) {
        public ReferenceBinding {
            pictureIds = pictureIds != null ? List.copyOf(pictureIds) : List.of();
            evidence = evidence != null ? List.copyOf(evidence) : List.of();
        }
    }

    public record Evidence(
            @JsonProperty(required = true) EvidenceSource source,
            @JsonProperty(required = true) String value
    ) {
    }

    public record ClarificationDecision(
            @JsonProperty(required = true) boolean needed,
            @JsonProperty(required = true) ClarificationReason reason,
            @JsonProperty(required = true) List<String> missingInformation,
            String suggestedQuestion
    ) {
        public ClarificationDecision {
            missingInformation = missingInformation != null
                    ? List.copyOf(missingInformation) : List.of();
        }
    }
}
