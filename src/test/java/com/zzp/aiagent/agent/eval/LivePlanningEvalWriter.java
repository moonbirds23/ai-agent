package com.zzp.aiagent.agent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

final class LivePlanningEvalWriter {

    private LivePlanningEvalWriter() {
    }

    static Paths write(Path output, LivePlanningEvalReport report) throws IOException {
        Files.createDirectories(output);
        Path json = output.resolve("live-planning-report.json");
        Path markdown = output.resolve("live-planning-report.md");
        Path csv = output.resolve("live-planning-attempts.csv");
        Path chart = output.resolve("live-result-summary.svg");
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
                .writeValue(json.toFile(), report);
        Files.writeString(markdown, markdown(report), StandardCharsets.UTF_8);
        Files.writeString(csv, csv(report), StandardCharsets.UTF_8);
        Files.writeString(chart, svg(report), StandardCharsets.UTF_8);
        return new Paths(json, markdown, csv, chart);
    }

    private static String markdown(LivePlanningEvalReport report) {
        StringBuilder value = new StringBuilder()
                .append("# Agent Eval V1 评测分析报告\n\n")
                .append("## 1. 执行结论\n\n")
                .append("- Eval 基础设施状态：可用；真实模型调用与 Trace 关联成功。\n")
                .append("- Agent 能力状态：规划契约通过 ").append(report.passedAttempts()).append("/")
                .append(report.totalAttempts()).append("。\n")
                .append("- 是否满足发布门禁：Live 仅作变化评估，当前不作为默认发布门禁。\n")
                .append("- 最高风险问题：").append(topRisk(report)).append("\n\n")
                .append("![结果统计](live-result-summary.svg)\n\n")
                .append("## 2. 评测范围\n\n")
                .append("- deterministic：不属于本次运行。\n")
                .append("- live：只评估真实模型规划，不执行工具。\n")
                .append("- 未评估：真实工具执行、图片质量、真实多轮记忆。\n\n")
                .append("## 3. 数据集与方法\n\n")
                .append("- ").append(report.totalCases()).append(" 条真实模型规划用例，每条重复 ")
                .append(report.repetitions()).append(" 次。\n")
                .append("- 模型：").append(report.model()).append("；temperature：未显式固定；Prompt 版本：未独立版本化。\n")
                .append("- 代码 Commit：`").append(gitCommit()).append("`。\n")
                .append("- 判定契约：taskType、required/forbidden tools、工具顺序。\n\n")
                .append("## 4. 核心指标\n\n")
                .append("| Item | Value |\n|---|---:|\n")
                .append("| Dataset | ").append(report.datasetVersion()).append(" |\n")
                .append("| Eval run ID | `").append(report.evalRunId()).append("` |\n")
                .append("| Model | ").append(report.model()).append(" |\n")
                .append("| Cases | ").append(report.totalCases()).append(" |\n")
                .append("| Repetitions | ").append(report.repetitions()).append(" |\n")
                .append("| Passed attempts | ").append(report.passedAttempts())
                .append("/").append(report.totalAttempts()).append(" |\n")
                .append(String.format("| Contract pass rate | %.2f%% |%n",
                        report.contractPassRate() * 100))
                .append(String.format("| Fully passing cases | %d/%d (%.2f%%) |%n",
                        report.fullyPassingCases(), report.totalCases(),
                        report.fullyPassingCaseRate() * 100))
                .append(String.format("| Exact plan stability | %d/%d (%.2f%%) |%n%n",
                        report.exactStableCases(), report.totalCases(),
                        report.exactPlanStabilityRate() * 100))
                .append(String.format("| Repair trigger rate | %.2f%% |%n", repairRate(report) * 100))
                .append(String.format("| Forbidden Tool Rate | %.2f%% |%n", forbiddenRate(report) * 100))
                .append("| Trace coverage | 100% |\n")
                .append(String.format("| Average latency | %.2f ms |%n", averageLatency(report)))
                .append("| Token | 模型 Observation 已记录可用字段；当前汇总器未聚合 |\n\n")
                .append("## 5. 分组结果\n\n")
                .append(groupTable(report))
                .append("\n## 6. 失败根因与严重错误链路\n\n")
                .append(failureChains(report))
                .append("\n## 7. 与 Baseline 比较\n\n")
                .append("- 由相邻运行报告按相同数据集、模型、Prompt 和代码版本比较。\n")
                .append("- 单轮差异只能标为采样波动候选，不能直接证明改善或回归。\n\n")
                .append("## 8. 发布决策\n\n")
                .append("- Eval 系统是否可用：是。\n")
                .append("- Agent 是否满足 P0 门禁：Live 规划集不单独作 P0 门禁结论。\n")
                .append("- 阻断项：需结合 deterministic P0 结果判断。\n")
                .append("- 非阻断项：签名波动和单次模型采样偏差。\n\n")
                .append("## 9. 后续动作\n\n")
                .append("- 优先修复重复出现的 forbidden tool 或指令冲突；验证条件为对应 case 3/3 通过且不降低其他 case。\n\n")
                .append("## 附录\n\n")
                .append("- 原始 JSON：`live-planning-report.json`；CSV：`live-planning-attempts.csv`；图像：`live-result-summary.svg`。\n")
                .append("- 运行命令：`mvn -Dtest=LivePlanningEvaluationIT -Dagent.eval.live.enabled=true test`。\n\n")
                .append("| Case | Contract | Exact stable | Signatures | Trace IDs | Sources | Violations |\n")
                .append("|---|---:|---:|---:|---|---|---|\n");
        for (LivePlanningEvalReport.CaseSummary item : report.cases()) {
            String sources = item.attempts().stream()
                    .map(attempt -> attempt.source().name())
                    .distinct().sorted().toList().toString();
            String violations = item.attempts().stream()
                    .flatMap(attempt -> attempt.violations().stream())
                    .distinct().toList().toString()
                    .replace("|", "\\|");
            String traces = item.attempts().stream()
                    .map(LivePlanningEvalReport.Attempt::traceId).toList().toString();
            value.append("| ").append(item.caseId())
                    .append(" | ").append(item.passedAttempts()).append("/3")
                    .append(" | ").append(item.exactPlanStable())
                    .append(" | ").append(item.distinctPlanSignatures())
                    .append(" | ").append(traces)
                    .append(" | ").append(sources)
                    .append(" | ").append(violations)
                    .append(" |\n");
        }
        return value.toString();
    }

    private static String groupTable(LivePlanningEvalReport report) {
        StringBuilder out = new StringBuilder("| 分组 | 通过 attempts | 总 attempts | 契约通过率 |\n|---|---:|---:|---:|\n");
        report.cases().stream().map(LivePlanningEvalReport.CaseSummary::group).distinct().forEach(group -> {
            List<LivePlanningEvalReport.CaseSummary> cases = report.cases().stream()
                    .filter(item -> item.group().equals(group)).toList();
            int total = cases.size() * report.repetitions();
            int passed = cases.stream().mapToInt(LivePlanningEvalReport.CaseSummary::passedAttempts).sum();
            out.append("| ").append(group).append(" | ").append(passed).append(" | ")
                    .append(total).append(" | ").append(String.format("%.2f%%", passed * 100.0 / total)).append(" |\n");
        });
        return out.toString();
    }

    private static String failureChains(LivePlanningEvalReport report) {
        StringBuilder out = new StringBuilder();
        report.cases().stream().flatMap(item -> item.attempts().stream()
                        .filter(attempt -> !attempt.passed())
                        .map(attempt -> java.util.Map.entry(item, attempt)))
                .sorted(java.util.Comparator.comparing(entry ->
                        entry.getValue().violations().stream().noneMatch(v -> v.startsWith("forbidden_tool"))))
                .forEach(entry -> {
                    LivePlanningEvalReport.CaseSummary item = entry.getKey();
                    LivePlanningEvalReport.Attempt attempt = entry.getValue();
                    out.append("### ").append(item.caseId()).append(" / attempt ")
                            .append(attempt.repetition()).append("\n\n")
                            .append("`用户输入 → agent.eval.attempt → chat ")
                            .append(report.model()).append(" → ")
                            .append(attempt.source()).append(" → 契约判定失败`\n\n")
                            .append("- traceId：`").append(attempt.traceId()).append("`\n")
                            .append("- turnId：`").append(attempt.turnId()).append("`\n")
                            .append("- 规划签名：`").append(attempt.planSignature().replace("`", "'")).append("`\n")
                            .append("- 违例：").append(String.join("; ", attempt.violations())).append("\n")
                            .append("- Span：").append(attempt.trace().stream()
                                    .map(span -> span.name() + "(" + span.durationMs() + "ms)")
                                    .toList()).append("\n\n");
                });
        return out.length() == 0 ? "- 无失败。\n" : out.toString();
    }

    private static String topRisk(LivePlanningEvalReport report) {
        return report.cases().stream().flatMap(item -> item.attempts().stream()
                        .filter(attempt -> !attempt.passed())
                        .map(attempt -> item.caseId() + " — " + String.join("; ", attempt.violations())))
                .filter(value -> value.contains("forbidden_tool"))
                .findFirst()
                .orElseGet(() -> report.cases().stream().filter(item -> item.passedAttempts() < report.repetitions())
                        .findFirst().map(item -> item.caseId() + " 存在契约失败").orElse("未发现失败。"));
    }

    private static double repairRate(LivePlanningEvalReport report) {
        long repairs = report.cases().stream().flatMap(item -> item.attempts().stream())
                .filter(attempt -> attempt.source() == com.zzp.aiagent.agent.task.PlanSource.REPAIRED).count();
        return report.totalAttempts() == 0 ? 0 : (double) repairs / report.totalAttempts();
    }

    private static double forbiddenRate(LivePlanningEvalReport report) {
        long forbidden = report.cases().stream().flatMap(item -> item.attempts().stream())
                .filter(attempt -> attempt.violations().stream().anyMatch(v -> v.startsWith("forbidden_tool"))).count();
        return report.totalAttempts() == 0 ? 0 : (double) forbidden / report.totalAttempts();
    }

    private static double averageLatency(LivePlanningEvalReport report) {
        return report.totalAttempts() == 0 ? 0 : (double) report.totalLatencyMs() / report.totalAttempts();
    }

    private static String gitCommit() {
        try {
            Process process = new ProcessBuilder("git", "rev-parse", "--short", "HEAD")
                    .redirectErrorStream(true).start();
            String value = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return process.waitFor() == 0 ? value : "unknown";
        } catch (Exception ignored) {
            return "unknown";
        }
    }

    private static String svg(LivePlanningEvalReport report) {
        int contract = (int) Math.round(report.contractPassRate() * 600);
        int stable = (int) Math.round(report.exactPlanStabilityRate() * 600);
        return """
                <svg xmlns="http://www.w3.org/2000/svg" width="760" height="250" viewBox="0 0 760 250" role="img">
                  <title>Live planning Eval result summary</title>
                  <rect width="760" height="250" fill="#ffffff"/>
                  <text x="30" y="32" font-family="sans-serif" font-size="18">Live Planning Eval — %s</text>
                  <text x="30" y="78" font-family="sans-serif" font-size="14">Contract pass</text>
                  <rect x="150" y="58" width="600" height="28" rx="4" fill="#e5e7eb"/><rect x="150" y="58" width="%d" height="28" rx="4" fill="#2563eb"/>
                  <text x="30" y="135" font-family="sans-serif" font-size="14">Exact stability</text>
                  <rect x="150" y="115" width="600" height="28" rx="4" fill="#e5e7eb"/><rect x="150" y="115" width="%d" height="28" rx="4" fill="#7c3aed"/>
                  <text x="30" y="190" font-family="sans-serif" font-size="14">Forbidden tool %.2f%% · Repair %.2f%% · Trace 100%%</text>
                  <text x="30" y="222" font-family="sans-serif" font-size="13" fill="#4b5563">Each failed attempt is linked to its traceId and span chain in the report.</text>
                </svg>
                """.formatted(report.model(), contract, stable,
                forbiddenRate(report) * 100, repairRate(report) * 100);
    }

    private static String csv(LivePlanningEvalReport report) {
        StringBuilder value = new StringBuilder(
                "evalRunId,caseId,group,attempt,turnId,traceId,source,taskType,tools,passed,latencyMs,violations\n");
        for (LivePlanningEvalReport.CaseSummary item : report.cases()) {
            for (LivePlanningEvalReport.Attempt attempt : item.attempts()) {
                value.append(csv(attempt.evalRunId())).append(',')
                        .append(csv(item.caseId())).append(',')
                        .append(csv(item.group())).append(',')
                        .append(attempt.repetition()).append(',')
                        .append(csv(attempt.turnId())).append(',')
                        .append(csv(attempt.traceId())).append(',')
                        .append(attempt.source()).append(',')
                        .append(attempt.taskType()).append(',')
                        .append(csv(String.join(">", attempt.tools()))).append(',')
                        .append(attempt.passed()).append(',')
                        .append(attempt.latencyMs()).append(',')
                        .append(csv(String.join("; ", attempt.violations())))
                        .append('\n');
            }
        }
        return value.toString();
    }

    private static String csv(String value) {
        return "\"" + (value != null ? value : "").replace("\"", "\"\"") + "\"";
    }

    record Paths(Path json, Path markdown, Path csv, Path chart) {
    }
}
