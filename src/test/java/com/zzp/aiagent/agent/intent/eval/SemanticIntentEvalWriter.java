package com.zzp.aiagent.agent.intent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.stream.Collectors;

final class SemanticIntentEvalWriter {

    private SemanticIntentEvalWriter() {
    }

    static Paths write(Path output, SemanticIntentEvalReport report) throws IOException {
        Files.createDirectories(output);
        Path json = output.resolve("semantic-intent-report.json");
        Path markdown = output.resolve("semantic-intent-report.md");
        Path csv = output.resolve("semantic-intent-attempts.csv");
        ObjectMapper mapper = new ObjectMapper()
                .enable(SerializationFeature.INDENT_OUTPUT);
        mapper.writeValue(json.toFile(), report);
        Files.writeString(markdown, markdown(report), StandardCharsets.UTF_8);
        Files.writeString(csv, csv(report), StandardCharsets.UTF_8);
        return new Paths(json, markdown, csv);
    }

    private static String markdown(SemanticIntentEvalReport report) {
        StringBuilder out = new StringBuilder()
                .append("# Semantic IntentFrame V1 Live Eval\n\n")
                .append("| Item | Value |\n|---|---:|\n")
                .append("| Dataset | ").append(report.datasetVersion()).append(" |\n")
                .append("| Schema | ").append(report.schemaVersion()).append(" |\n")
                .append("| Prompt hash | `").append(report.promptHash()).append("` |\n")
                .append("| Model | ").append(report.model()).append(" |\n")
                .append("| Cases | ").append(report.totalCases()).append(" |\n")
                .append("| Repetitions | ").append(report.repetitions()).append(" |\n")
                .append("| Semantic contract | ")
                .append(rate(report.passedAttempts(), report.totalAttempts())).append(" |\n")
                .append("| Schema valid | ")
                .append(rate(report.schemaValidAttempts(), report.totalAttempts())).append(" |\n")
                .append("| Program ready | ")
                .append(rate(report.programReadyAttempts(), report.totalAttempts())).append(" |\n")
                .append("| Fully passing cases | ")
                .append(report.fullyPassingCases()).append("/").append(report.totalCases()).append(" |\n")
                .append("| Stable semantic signatures | ")
                .append(report.stableCases()).append("/").append(report.totalCases()).append(" |\n")
                .append("| Average latency | ")
                .append(String.format(Locale.ROOT, "%.2f ms",
                        report.totalAttempts() > 0
                                ? (double) report.totalLatencyMs() / report.totalAttempts() : 0))
                .append(" |\n\n")
                .append("## Group results\n\n")
                .append("| Group | Passed | Total | Rate |\n|---|---:|---:|---:|\n");
        report.groups().forEach((group, summary) -> out
                .append("| ").append(group).append(" | ")
                .append(summary.passedAttempts()).append(" | ")
                .append(summary.totalAttempts()).append(" | ")
                .append(rate(summary.passedAttempts(), summary.totalAttempts()))
                .append(" |\n"));
        out.append("\n## Cases\n\n")
                .append("| Case | Split | Contract | Stable | Signatures | Violations |\n")
                .append("|---|---|---:|---:|---:|---|\n");
        for (SemanticIntentEvalReport.CaseSummary item : report.cases()) {
            String violations = item.attempts().stream()
                    .flatMap(attempt -> attempt.result().violations().stream())
                    .distinct()
                    .collect(Collectors.joining("; "));
            out.append("| ").append(item.caseId()).append(" | ")
                    .append(item.split()).append(" | ")
                    .append(item.passedAttempts()).append("/").append(report.repetitions())
                    .append(" | ").append(item.semanticStable())
                    .append(" | ").append(item.distinctSignatures())
                    .append(" | ").append(escapeMarkdown(violations)).append(" |\n");
        }
        return out.toString();
    }

    private static String csv(SemanticIntentEvalReport report) {
        StringBuilder out = new StringBuilder(
                "caseId,group,split,priority,repetition,passed,schemaValid,programReady,"
                        + "latencyMs,signature,parseError,violations\n");
        for (SemanticIntentEvalReport.CaseSummary item : report.cases()) {
            for (SemanticIntentEvalReport.Attempt attempt : item.attempts()) {
                SemanticIntentCaseResult result = attempt.result();
                out.append(csv(item.caseId())).append(',')
                        .append(csv(item.group())).append(',')
                        .append(csv(item.split())).append(',')
                        .append(csv(item.priority())).append(',')
                        .append(attempt.repetition()).append(',')
                        .append(result.passed()).append(',')
                        .append(result.schemaValid()).append(',')
                        .append(result.programReady()).append(',')
                        .append(attempt.latencyMs()).append(',')
                        .append(csv(result.semanticSignature())).append(',')
                        .append(csv(attempt.parseError())).append(',')
                        .append(csv(String.join("; ", result.violations())))
                        .append('\n');
            }
        }
        return out.toString();
    }

    private static String rate(int numerator, int denominator) {
        return String.format(Locale.ROOT, "%d/%d (%.2f%%)", numerator, denominator,
                denominator > 0 ? 100.0 * numerator / denominator : 0);
    }

    private static String csv(String value) {
        String safe = value != null ? value : "";
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    private static String escapeMarkdown(String value) {
        return value != null ? value.replace("|", "\\|") : "";
    }

    record Paths(Path json, Path markdown, Path csv) {
    }
}
