package com.zzp.aiagent.agent.intent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class SemanticIntentDatasetLoader {

    private static final String RESOURCE = "semantic-intent-eval/v1/cases.jsonl";
    private final ObjectMapper mapper = new ObjectMapper();

    LoadResult loadAndValidate() throws IOException {
        InputStream input = getClass().getClassLoader().getResourceAsStream(RESOURCE);
        if (input == null) {
            throw new IOException("Dataset not found: " + RESOURCE);
        }

        List<SemanticIntentEvalCase> cases = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (line.isBlank()) {
                    continue;
                }
                try {
                    SemanticIntentEvalCase evalCase =
                            mapper.readValue(line, SemanticIntentEvalCase.class);
                    validate(evalCase, lineNumber, ids, errors);
                    if (evalCase.enabled()) {
                        cases.add(evalCase);
                    }
                } catch (Exception e) {
                    errors.add("line " + lineNumber + ": " + e.getMessage());
                }
            }
        }
        return new LoadResult(List.copyOf(cases), List.copyOf(errors));
    }

    private static void validate(SemanticIntentEvalCase item, int line,
                                 Set<String> ids, List<String> errors) {
        if (item.caseId() == null || item.caseId().isBlank()) {
            errors.add("line " + line + ": caseId is required");
        } else if (!ids.add(item.caseId())) {
            errors.add("line " + line + ": duplicate caseId=" + item.caseId());
        }
        if (item.group() == null || item.group().isBlank()) {
            errors.add("line " + line + ": group is required");
        }
        if (item.split() == null || !Set.of("development", "validation", "holdout")
                .contains(item.split())) {
            errors.add("line " + line + ": split must be development/validation/holdout");
        }
        if (item.input() == null || item.input().currentMessage() == null
                || item.input().currentMessage().isBlank()) {
            errors.add("line " + line + ": currentMessage is required");
        }
        if (item.expected() == null || item.expected().interactionType() == null
                || item.expected().primaryGoal() == null) {
            errors.add("line " + line + ": expected interactionType/primaryGoal are required");
        }
    }

    record LoadResult(List<SemanticIntentEvalCase> cases, List<String> errors) {
    }
}
