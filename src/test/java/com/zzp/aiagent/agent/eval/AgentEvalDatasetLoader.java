package com.zzp.aiagent.agent.eval;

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

/**
 * Loads Agent Eval JSONL datasets and rejects ambiguous contracts before execution.
 */
public final class AgentEvalDatasetLoader {

    private final ObjectMapper mapper;
    private final String casesResource;

    public AgentEvalDatasetLoader(ObjectMapper mapper, String casesResource) {
        this.mapper = mapper;
        this.casesResource = casesResource;
    }

    public static AgentEvalDatasetLoader fromClasspath(String datasetBase) {
        String base = datasetBase.endsWith("/") ? datasetBase : datasetBase + "/";
        return new AgentEvalDatasetLoader(new ObjectMapper(), base + "cases.jsonl");
    }

    public LoadResult loadAndValidate() throws IOException {
        List<AgentEvalCase> cases = load();
        List<String> errors = validate(cases);
        return new LoadResult(cases, errors);
    }

    private List<AgentEvalCase> load() throws IOException {
        List<AgentEvalCase> cases = new ArrayList<>();
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(casesResource)) {
            if (input == null) {
                throw new IOException("Agent Eval cases not found: " + casesResource);
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String line;
                int lineNumber = 0;
                while ((line = reader.readLine()) != null) {
                    lineNumber++;
                    String value = line.strip();
                    if (value.isEmpty() || value.startsWith("#")) {
                        continue;
                    }
                    try {
                        AgentEvalCase evalCase = mapper.readValue(value, AgentEvalCase.class);
                        if (evalCase.enabled()) {
                            cases.add(evalCase);
                        }
                    } catch (Exception e) {
                        throw new IOException("Invalid Agent Eval case at line "
                                + lineNumber + ": " + e.getMessage(), e);
                    }
                }
            }
        }
        return List.copyOf(cases);
    }

    private static List<String> validate(List<AgentEvalCase> cases) {
        List<String> errors = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (AgentEvalCase evalCase : cases) {
            String id = evalCase.caseId();
            if (id == null || id.isBlank()) {
                errors.add("caseId is required");
                continue;
            }
            if (!ids.add(id)) {
                errors.add("duplicate caseId: " + id);
            }
            if (evalCase.group() == null || evalCase.group().isBlank()) {
                errors.add("[" + id + "] group is required");
            }
            if (evalCase.input() == null || evalCase.input().message() == null
                    || evalCase.input().message().isBlank()) {
                errors.add("[" + id + "] input.message is required");
            }
            if (evalCase.expected() == null || evalCase.expected().taskType() == null
                    || evalCase.expected().status() == null) {
                errors.add("[" + id + "] expected taskType and status are required");
                continue;
            }
            Set<String> required = new HashSet<>(evalCase.expected().requiredTools());
            required.retainAll(evalCase.expected().forbiddenTools());
            if (!required.isEmpty()) {
                errors.add("[" + id + "] tools cannot be both required and forbidden: " + required);
            }
        }
        return List.copyOf(errors);
    }

    public record LoadResult(List<AgentEvalCase> cases, List<String> errors) {
        public boolean valid() {
            return errors.isEmpty();
        }
    }
}
