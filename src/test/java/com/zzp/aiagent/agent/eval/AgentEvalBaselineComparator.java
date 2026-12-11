package com.zzp.aiagent.agent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Detects new regressions while allowing known failures to remain visible and
 * existing failures to improve.
 */
public final class AgentEvalBaselineComparator {

    private AgentEvalBaselineComparator() {
    }

    public static Comparison compare(AgentEvalReport current, String baselineResource)
            throws IOException {
        AgentEvalReport baseline;
        try (InputStream input = AgentEvalBaselineComparator.class.getClassLoader()
                .getResourceAsStream(baselineResource)) {
            if (input == null) {
                throw new IOException("Agent Eval baseline not found: " + baselineResource);
            }
            baseline = new ObjectMapper().readValue(input, AgentEvalReport.class);
        }
        return compare(current, baseline);
    }

    public static Comparison compare(AgentEvalReport current, AgentEvalReport baseline) {
        List<String> regressions = new ArrayList<>();
        if (!baseline.datasetVersion().equals(current.datasetVersion())) {
            regressions.add("dataset version changed: baseline=" + baseline.datasetVersion()
                    + " current=" + current.datasetVersion());
        }

        Map<String, AgentEvalCaseResult> baselineById = index(baseline.results());
        Map<String, AgentEvalCaseResult> currentById = index(current.results());
        if (!baselineById.keySet().equals(currentById.keySet())) {
            regressions.add("case IDs changed; update baseline explicitly after review");
        }

        for (Map.Entry<String, AgentEvalCaseResult> entry : baselineById.entrySet()) {
            AgentEvalCaseResult currentResult = currentById.get(entry.getKey());
            if (currentResult == null) {
                continue;
            }
            AgentEvalCaseResult baselineResult = entry.getValue();
            if (baselineResult.passed() && !currentResult.passed()) {
                regressions.add(entry.getKey() + " changed PASS -> FAIL: "
                        + currentResult.violations());
                continue;
            }
            if (!baselineResult.passed() && !currentResult.passed()) {
                Set<String> known = Set.copyOf(baselineResult.violations());
                List<String> newViolations = currentResult.violations().stream()
                        .filter(violation -> !known.contains(violation))
                        .toList();
                if (!newViolations.isEmpty()) {
                    regressions.add(entry.getKey()
                            + " gained new violations: " + newViolations);
                }
            }
        }
        return new Comparison(regressions.isEmpty(), List.copyOf(regressions));
    }

    private static Map<String, AgentEvalCaseResult> index(List<AgentEvalCaseResult> results) {
        Map<String, AgentEvalCaseResult> indexed = new LinkedHashMap<>();
        for (AgentEvalCaseResult result : results) {
            indexed.put(result.caseId(), result);
        }
        return indexed;
    }

    public record Comparison(boolean passed, List<String> regressions) {
    }
}
