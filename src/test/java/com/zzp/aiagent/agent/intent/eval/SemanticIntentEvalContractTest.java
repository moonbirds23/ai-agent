package com.zzp.aiagent.agent.intent.eval;

import com.zzp.aiagent.agent.intent.IntentFrame;
import org.junit.jupiter.api.Test;
import org.springframework.ai.converter.BeanOutputConverter;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class SemanticIntentEvalContractTest {

    @Test
    void datasetCoversFortyFiveSingleTurnCasesWithoutContractErrors() throws Exception {
        SemanticIntentDatasetLoader.LoadResult dataset =
                new SemanticIntentDatasetLoader().loadAndValidate();

        assertThat(dataset.errors()).isEmpty();
        assertThat(dataset.cases()).hasSize(45);
        assertThat(dataset.cases()).extracting(SemanticIntentEvalCase::caseId)
                .doesNotHaveDuplicates();
        assertThat(dataset.cases()).extracting(SemanticIntentEvalCase::split)
                .contains("development", "validation", "holdout");
        assertThat(dataset.cases()).extracting(SemanticIntentEvalCase::group)
                .contains(
                        "conversation",
                        "image_generation",
                        "image_analysis",
                        "search_and_reference",
                        "composed_workflow",
                        "gallery_management",
                        "discovery_and_research",
                        "ambiguity_and_conflict");
    }

    @Test
    void datasetExercisesEveryExecutableProjectOperation() throws Exception {
        SemanticIntentDatasetLoader.LoadResult dataset =
                new SemanticIntentDatasetLoader().loadAndValidate();
        Set<IntentFrame.OperationType> covered = dataset.cases().stream()
                .flatMap(item -> java.util.stream.Stream.of(
                        item.expected().requiredOperations(),
                        item.expected().forbiddenOperations(),
                        item.expected().mentionedOnlyOperations()))
                .flatMap(java.util.Collection::stream)
                .collect(Collectors.toSet());

        assertThat(covered).contains(
                IntentFrame.OperationType.SEARCH_GALLERY,
                IntentFrame.OperationType.READ_GALLERY_PICTURE,
                IntentFrame.OperationType.ANALYZE_IMAGE,
                IntentFrame.OperationType.SEARCH_WEB_IMAGES,
                IntentFrame.OperationType.IMPORT_WEB_IMAGE,
                IntentFrame.OperationType.GENERATE_IMAGE,
                IntentFrame.OperationType.SAVE_GENERATED_IMAGE,
                IntentFrame.OperationType.LIST_STYLE_TEMPLATES,
                IntentFrame.OperationType.FAVORITE_PICTURE,
                IntentFrame.OperationType.UNFAVORITE_PICTURE,
                IntentFrame.OperationType.UPDATE_PICTURE_METADATA,
                IntentFrame.OperationType.DELETE_PICTURE,
                IntentFrame.OperationType.SEARCH_WEB);
    }

    @Test
    void generatedSchemaContainsSemanticContractFields() {
        BeanOutputConverter<IntentFrame> converter =
                new BeanOutputConverter<>(IntentFrame.class);

        assertThat(converter.getJsonSchema())
                .contains("interactionType")
                .contains("primaryGoal")
                .contains("operations")
                .contains("directive")
                .contains("constraints")
                .contains("references")
                .contains("clarification")
                .contains("\"required\"")
                .contains("\"const\" : \"INTENT_FRAME_V1\"");
    }

    @Test
    void promptDefinesCriticalSemanticBoundaries() throws Exception {
        SemanticIntentPromptFactory prompts = new SemanticIntentPromptFactory();
        BeanOutputConverter<IntentFrame> converter =
                new BeanOutputConverter<>(IntentFrame.class);
        String prompt = prompts.systemPrompt(converter);

        assertThat(prompt)
                .contains("Style, color, composition")
                .contains("Saving to a gallery and searching a gallery are different")
                .contains("MENTIONED_ONLY")
                .contains("MISSING_CONTEXT")
                .contains("saveGeneratedToGallery=false");
        assertThat(prompts.promptHash(converter)).hasSize(16);
    }

    @Test
    void splitSizesAreFrozenForLaterPromptIteration() throws Exception {
        SemanticIntentDatasetLoader.LoadResult dataset =
                new SemanticIntentDatasetLoader().loadAndValidate();
        Map<String, Long> counts = dataset.cases().stream()
                .collect(Collectors.groupingBy(
                        SemanticIntentEvalCase::split, Collectors.counting()));

        assertThat(counts).containsEntry("development", 24L)
                .containsEntry("validation", 11L)
                .containsEntry("holdout", 10L);
    }

    @Test
    void evaluatorAcceptsGroundedSemanticsAndRejectsInventedExecution() throws Exception {
        SemanticIntentEvalCase evalCase =
                new SemanticIntentDatasetLoader().loadAndValidate().cases().getFirst();
        IntentFrame valid = new IntentFrame(
                IntentFrame.SCHEMA_VERSION,
                IntentFrame.InteractionType.SOCIAL_CHAT,
                IntentFrame.PrimaryGoal.CHAT_RESPONSE,
                List.of(),
                List.of(),
                List.of(),
                new IntentFrame.ClarificationDecision(
                        false, IntentFrame.ClarificationReason.NONE, List.of(), null));

        SemanticIntentCaseResult validResult =
                SemanticIntentEvaluator.evaluate(evalCase, valid);

        assertThat(validResult.passed()).isTrue();
        assertThat(validResult.schemaValid()).isTrue();
        assertThat(validResult.programReady()).isTrue();

        IntentFrame inventedExecution = new IntentFrame(
                IntentFrame.SCHEMA_VERSION,
                IntentFrame.InteractionType.ACTION_REQUEST,
                IntentFrame.PrimaryGoal.IMAGE_GENERATION,
                List.of(new IntentFrame.IntentOperation(
                        "op-1",
                        IntentFrame.OperationType.GENERATE_IMAGE,
                        IntentFrame.OperationDirective.REQUIRED,
                        1,
                        List.of("op-1"),
                        new IntentFrame.OperationTarget(
                                IntentFrame.TargetType.GENERATED_IMAGE,
                                List.of(),
                                null,
                                "invented"),
                        "invented",
                        List.of())),
                List.of(),
                List.of(),
                new IntentFrame.ClarificationDecision(
                        false, IntentFrame.ClarificationReason.NONE, List.of(), null));

        SemanticIntentCaseResult invalidResult =
                SemanticIntentEvaluator.evaluate(evalCase, inventedExecution);

        assertThat(invalidResult.passed()).isFalse();
        assertThat(invalidResult.schemaValid()).isFalse();
        assertThat(invalidResult.programReady()).isFalse();
        assertThat(invalidResult.violations())
                .anyMatch(item -> item.startsWith("interaction_type"))
                .anyMatch(item -> item.startsWith("schema_self_operation_dependency"))
                .anyMatch(item -> item.startsWith("program_fact_without_evidence"));
    }
}
