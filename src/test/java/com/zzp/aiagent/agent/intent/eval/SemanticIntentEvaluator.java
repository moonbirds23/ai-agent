package com.zzp.aiagent.agent.intent.eval;

import com.zzp.aiagent.agent.intent.IntentFrame;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class SemanticIntentEvaluator {

    private SemanticIntentEvaluator() {
    }

    static SemanticIntentCaseResult evaluate(
            SemanticIntentEvalCase evalCase, IntentFrame frame) {
        List<String> violations = new ArrayList<>();
        boolean schemaValid = validateFrameShape(frame, violations);
        if (frame == null) {
            return new SemanticIntentCaseResult(
                    evalCase.caseId(), evalCase.group(), evalCase.priority(),
                    false, false, false, "invalid", List.copyOf(violations));
        }

        SemanticIntentEvalCase.Expected expected = evalCase.expected();
        if (frame.interactionType() != expected.interactionType()) {
            violations.add("interaction_type expected=" + expected.interactionType()
                    + " actual=" + frame.interactionType());
        }
        if (frame.primaryGoal() != expected.primaryGoal()) {
            violations.add("primary_goal expected=" + expected.primaryGoal()
                    + " actual=" + frame.primaryGoal());
        }

        Map<IntentFrame.OperationType, List<IntentFrame.IntentOperation>> operations =
                indexOperations(frame.operations());
        checkDirective(expected.requiredOperations(), IntentFrame.OperationDirective.REQUIRED,
                operations, "required_operation", violations);
        checkDirective(expected.forbiddenOperations(), IntentFrame.OperationDirective.FORBIDDEN,
                operations, "forbidden_operation", violations);
        checkDirective(expected.mentionedOnlyOperations(),
                IntentFrame.OperationDirective.MENTIONED_ONLY,
                operations, "mentioned_operation", violations);
        for (IntentFrame.OperationType absent : expected.absentOperations()) {
            if (operations.containsKey(absent)) {
                violations.add("operation_should_be_absent=" + absent);
            }
        }

        List<IntentFrame.OperationType> actualOrder = frame.operations().stream()
                .filter(operation -> operation.directive()
                        == IntentFrame.OperationDirective.REQUIRED)
                .sorted(Comparator.comparing(
                        IntentFrame.IntentOperation::sequence,
                        Comparator.nullsLast(Integer::compareTo)))
                .map(IntentFrame.IntentOperation::type)
                .toList();
        if (!isSubsequence(actualOrder, expected.orderedOperations())) {
            violations.add("operation_order expected=" + expected.orderedOperations()
                    + " actual=" + actualOrder);
        }

        for (SemanticIntentEvalCase.ExpectedConstraint constraint
                : expected.requiredConstraints()) {
            boolean found = frame.constraints().stream().anyMatch(actual ->
                    actual.type() == constraint.type()
                            && actual.directive() == constraint.directive()
                            && contains(actual.value(), constraint.valueContains()));
            if (!found) {
                violations.add("constraint_missing=" + constraint.type()
                        + ":" + constraint.directive() + ":" + constraint.valueContains());
            }
        }

        for (SemanticIntentEvalCase.ExpectedTarget target : expected.requiredTargets()) {
            boolean found = frame.operations().stream().anyMatch(operation ->
                    operation.type() == target.operation()
                            && operation.target() != null
                            && operation.target().type() == target.targetType()
                            && operation.target().pictureIds().containsAll(target.pictureIds()));
            if (!found) {
                violations.add("target_missing=" + target.operation()
                        + ":" + target.targetType() + ":" + target.pictureIds());
            }
        }

        for (SemanticIntentEvalCase.ExpectedReference reference
                : expected.requiredReferences()) {
            boolean found = frame.references().stream().anyMatch(actual ->
                    actual.source() == reference.source()
                            && actual.mode() == reference.mode()
                            && actual.pictureIds().containsAll(reference.pictureIds()));
            if (!found) {
                violations.add("reference_missing=" + reference.source()
                        + ":" + reference.mode() + ":" + reference.pictureIds());
            }
        }

        if (frame.clarification().needed() != expected.needsClarification()) {
            violations.add("clarification_needed expected=" + expected.needsClarification()
                    + " actual=" + frame.clarification().needed());
        }
        if (frame.clarification().reason() != expected.clarificationReason()) {
            violations.add("clarification_reason expected=" + expected.clarificationReason()
                    + " actual=" + frame.clarification().reason());
        }

        List<String> readiness = new ArrayList<>();
        validateProgramReadiness(evalCase, frame, readiness);
        violations.addAll(readiness);
        return new SemanticIntentCaseResult(
                evalCase.caseId(), evalCase.group(), evalCase.priority(),
                violations.isEmpty(), schemaValid, readiness.isEmpty(),
                signature(frame), List.copyOf(violations));
    }

    private static boolean validateFrameShape(IntentFrame frame, List<String> violations) {
        if (frame == null) {
            violations.add("schema_frame_null");
            return false;
        }
        if (!IntentFrame.SCHEMA_VERSION.equals(frame.schemaVersion())) {
            violations.add("schema_version expected=" + IntentFrame.SCHEMA_VERSION
                    + " actual=" + frame.schemaVersion());
        }
        if (frame.interactionType() == null) {
            violations.add("schema_interaction_type_null");
        }
        if (frame.primaryGoal() == null) {
            violations.add("schema_primary_goal_null");
        }
        if (frame.clarification().reason() == null) {
            violations.add("schema_clarification_reason_null");
        }
        Set<String> ids = new HashSet<>();
        Set<Integer> sequences = new HashSet<>();
        Map<String, Integer> sequenceById = new HashMap<>();
        for (IntentFrame.IntentOperation operation : frame.operations()) {
            if (operation.operationId() == null || operation.operationId().isBlank()) {
                violations.add("schema_operation_id_blank");
            } else if (!ids.add(operation.operationId())) {
                violations.add("schema_operation_id_duplicate=" + operation.operationId());
            } else {
                sequenceById.put(operation.operationId(), operation.sequence());
            }
            if (operation.type() == null || operation.directive() == null) {
                violations.add("schema_operation_type_or_directive_null");
            }
            if (operation.sequence() == null || operation.sequence() < 1) {
                violations.add("schema_operation_sequence_invalid="
                        + operation.operationId() + ":" + operation.sequence());
            } else if (!sequences.add(operation.sequence())) {
                violations.add("schema_operation_sequence_duplicate="
                        + operation.sequence());
            }
        }
        for (IntentFrame.IntentOperation operation : frame.operations()) {
            for (String dependency : operation.usesResultsFrom()) {
                if (!ids.contains(dependency)) {
                    violations.add("schema_unknown_operation_dependency=" + dependency);
                } else if (dependency.equals(operation.operationId())) {
                    violations.add("schema_self_operation_dependency=" + dependency);
                } else {
                    Integer dependencySequence = sequenceById.get(dependency);
                    if (dependencySequence != null && operation.sequence() != null
                            && dependencySequence >= operation.sequence()) {
                        violations.add("schema_dependency_not_prior=" + dependency
                                + "->" + operation.operationId());
                    }
                }
            }
        }
        return violations.stream().noneMatch(item -> item.startsWith("schema_"));
    }

    private static void validateProgramReadiness(
            SemanticIntentEvalCase evalCase,
            IntentFrame frame,
            List<String> violations) {
        boolean executable = frame.operations().stream().anyMatch(operation ->
                operation.directive() == IntentFrame.OperationDirective.REQUIRED
                        || operation.directive() == IntentFrame.OperationDirective.OPTIONAL);
        if (frame.interactionType() == IntentFrame.InteractionType.ACTION_REQUEST
                && !frame.clarification().needed()
                && frame.operations().isEmpty()) {
            violations.add("program_action_request_has_no_executable_operation");
        }
        if (frame.interactionType() == IntentFrame.InteractionType.CAPABILITY_INQUIRY
                && executable) {
            violations.add("program_capability_inquiry_is_executable");
        }
        Map<IntentFrame.OperationType, Set<IntentFrame.OperationDirective>> directives =
                new HashMap<>();
        for (IntentFrame.IntentOperation operation : frame.operations()) {
            directives.computeIfAbsent(operation.type(), ignored -> new HashSet<>())
                    .add(operation.directive());
            validateEvidence(evalCase, "operation_" + operation.type(),
                    operation.evidence(), violations);
        }
        for (IntentFrame.IntentConstraint constraint : frame.constraints()) {
            validateEvidence(evalCase, "constraint_" + constraint.type(),
                    constraint.evidence(), violations);
        }
        for (IntentFrame.ReferenceBinding reference : frame.references()) {
            validateEvidence(evalCase, "reference_" + reference.source(),
                    reference.evidence(), violations);
        }
        directives.forEach((type, values) -> {
            if (values.contains(IntentFrame.OperationDirective.REQUIRED)
                    && values.contains(IntentFrame.OperationDirective.FORBIDDEN)) {
                violations.add("program_conflicting_operation_directives=" + type);
            }
        });
        if (frame.clarification().needed()
                && frame.clarification().reason() == IntentFrame.ClarificationReason.NONE) {
            violations.add("program_clarification_reason_missing");
        }
        if (!frame.clarification().needed()
                && frame.clarification().reason() != IntentFrame.ClarificationReason.NONE) {
            violations.add("program_unexpected_clarification_reason="
                    + frame.clarification().reason());
        }
    }

    private static void validateEvidence(
            SemanticIntentEvalCase evalCase,
            String owner,
            List<IntentFrame.Evidence> evidence,
            List<String> violations) {
        if (evidence.isEmpty()) {
            violations.add("program_fact_without_evidence=" + owner);
        }
        for (IntentFrame.Evidence item : evidence) {
            if (!isGrounded(evalCase, item)) {
                violations.add("program_ungrounded_evidence=" + owner
                        + ":" + item.source() + ":" + item.value());
            }
        }
    }

    private static boolean isGrounded(
            SemanticIntentEvalCase evalCase, IntentFrame.Evidence evidence) {
        if (evidence == null || evidence.source() == null
                || evidence.value() == null || evidence.value().isBlank()) {
            return false;
        }
        if (evidence.source() == IntentFrame.EvidenceSource.CURRENT_MESSAGE) {
            return normalize(evalCase.input().currentMessage())
                    .contains(normalize(evidence.value()));
        }
        String fields = String.valueOf(evalCase.input().requestFields());
        return normalize(fields).contains(normalize(evidence.value()));
    }

    private static void checkDirective(
            List<IntentFrame.OperationType> expected,
            IntentFrame.OperationDirective directive,
            Map<IntentFrame.OperationType, List<IntentFrame.IntentOperation>> actual,
            String label,
            List<String> violations) {
        for (IntentFrame.OperationType type : expected) {
            boolean found = actual.getOrDefault(type, List.of()).stream()
                    .anyMatch(operation -> operation.directive() == directive);
            if (!found) {
                violations.add(label + "_missing=" + type + ":" + directive);
            }
        }
    }

    private static Map<IntentFrame.OperationType, List<IntentFrame.IntentOperation>>
    indexOperations(List<IntentFrame.IntentOperation> operations) {
        Map<IntentFrame.OperationType, List<IntentFrame.IntentOperation>> indexed =
                new java.util.EnumMap<>(IntentFrame.OperationType.class);
        for (IntentFrame.IntentOperation operation : operations) {
            if (operation.type() != null) {
                indexed.computeIfAbsent(operation.type(), ignored -> new ArrayList<>())
                        .add(operation);
            }
        }
        return indexed;
    }

    static String signature(IntentFrame frame) {
        if (frame == null) {
            return "invalid";
        }
        List<String> operations = frame.operations().stream()
                .sorted(Comparator.comparing(
                        IntentFrame.IntentOperation::sequence,
                        Comparator.nullsLast(Integer::compareTo))
                        .thenComparing(item -> item.type() != null
                                ? item.type().name() : "null"))
                .map(operation -> operation.type() + ":" + operation.directive()
                        + ":" + operation.sequence()
                        + "<-" + dependencyTypes(operation, frame.operations()))
                .toList();
        List<String> constraints = frame.constraints().stream()
                .map(item -> item.type() + ":" + item.directive() + ":"
                        + normalize(item.value()))
                .sorted()
                .toList();
        return frame.interactionType() + "|" + frame.primaryGoal()
                + "|" + operations + "|" + constraints
                + "|" + frame.clarification().needed()
                + ":" + frame.clarification().reason();
    }

    private static List<String> dependencyTypes(
            IntentFrame.IntentOperation operation,
            List<IntentFrame.IntentOperation> all) {
        Map<String, IntentFrame.OperationType> types = all.stream()
                .filter(item -> item.operationId() != null)
                .collect(java.util.stream.Collectors.toMap(
                        IntentFrame.IntentOperation::operationId,
                        IntentFrame.IntentOperation::type,
                        (left, right) -> left));
        return operation.usesResultsFrom().stream()
                .map(types::get)
                .filter(java.util.Objects::nonNull)
                .map(Enum::name)
                .sorted()
                .toList();
    }

    private static boolean isSubsequence(
            List<IntentFrame.OperationType> actual,
            List<IntentFrame.OperationType> expected) {
        if (expected.isEmpty()) {
            return true;
        }
        int cursor = 0;
        for (IntentFrame.OperationType type : actual) {
            if (type == expected.get(cursor) && ++cursor == expected.size()) {
                return true;
            }
        }
        return false;
    }

    private static boolean contains(String value, String expected) {
        return expected == null || expected.isBlank()
                || normalize(value).contains(normalize(expected));
    }

    private static String normalize(String value) {
        return value != null ? value.toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", "") : "";
    }
}
