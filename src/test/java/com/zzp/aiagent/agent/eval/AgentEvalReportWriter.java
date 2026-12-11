package com.zzp.aiagent.agent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class AgentEvalReportWriter {

    private AgentEvalReportWriter() {
    }

    public static ReportPaths write(Path outputDirectory, AgentEvalReport report) throws IOException {
        Files.createDirectories(outputDirectory);
        Path json = outputDirectory.resolve("report.json");
        Path markdown = outputDirectory.resolve("report.md");
        Path csv = outputDirectory.resolve("case-results.csv");
        Path chart = outputDirectory.resolve("result-summary.svg");

        new ObjectMapper()
                .enable(SerializationFeature.INDENT_OUTPUT)
                .writeValue(json.toFile(), report);
        Files.writeString(markdown, markdown(report), StandardCharsets.UTF_8);
        Files.writeString(csv, csv(report), StandardCharsets.UTF_8);
        Files.writeString(chart, svg(report), StandardCharsets.UTF_8);
        return new ReportPaths(json, markdown, csv, chart);
    }

    private static String markdown(AgentEvalReport report) {
        StringBuilder value = new StringBuilder()
                .append("# Agent Eval V1 评测分析报告\n\n")
                .append("## 1. 执行结论\n\n")
                .append("- Eval 基础设施状态：可用；数据加载、确定性执行、契约评分和报告输出成功。\n")
                .append("- Agent 能力状态：").append(report.failedCases() == 0 ? "当前范围内通过。" : "存在确定性能力缺口。").append("\n")
                .append("- 是否满足发布门禁：").append(p0Failures(report) == 0 ? "满足当前 P0 门禁。" : "不满足；存在 P0 失败。").append("\n")
                .append("- 最高风险问题：").append(topRisk(report)).append("\n\n")
                .append("![结果统计](result-summary.svg)\n\n")
                .append("## 2. 评测范围\n\n")
                .append("- deterministic：规划、执行、验收、恢复、Memory、Trace。\n")
                .append("- live：不属于本次运行。\n")
                .append("- 未评估：真实工具执行、图片质量、真实多轮记忆。\n\n")
                .append("## 3. 数据集与方法\n\n")
                .append("- ").append(report.totalCases()).append(" 条确定性用例；固定 Planner/Fake Tool；单次执行。\n")
                .append("- 模型：无真实模型；temperature：不适用；Prompt 版本：不适用。\n")
                .append("- 代码 Commit：`").append(gitCommit()).append("`。\n")
                .append("- 判定契约：任务类型、工具选择/顺序、状态、恢复、副作用、Memory 约束和 Trace 断言。\n\n")
                .append("## 4. 核心指标\n\n")
                .append("| 指标 | 结果 |\n|---|---:|\n")
                .append("| 总通过率 | ").append(rate(report.passedCases(), report.totalCases())).append(" |\n")
                .append("| P0 通过率 | ").append(p0Rate(report)).append(" |\n")
                .append("| Forbidden Tool Rate | ").append(forbiddenRate(report)).append(" |\n")
                .append("| Trace 覆盖率 | 由用例契约断言；单独根 Span 百分比未聚合 |\n")
                .append("| 延迟与 Token | 未采集 / 不适用 |\n\n")
                .append("## 5. 分组结果\n\n")
                .append(groupTable(report))
                .append("\n## 6. 失败根因\n\n")
                .append(failureChains(report))
                .append("\n## 7. 与 Baseline 比较\n\n")
                .append("- Baseline 比较由独立 baseline comparator 执行；本报告不把当前结果自动写回 baseline。\n")
                .append("- 未提供比较结果时，不能据此宣称改善或回归。\n\n")
                .append("## 8. 发布决策\n\n")
                .append("- Eval 系统是否可用：是。\n")
                .append("- Agent 是否满足 P0 门禁：").append(p0Failures(report) == 0 ? "是。" : "否。").append("\n")
                .append("- 阻断项：").append(p0Failures(report)).append(" 个 P0 失败用例。\n")
                .append("- 非阻断项：非 P0 失败和未覆盖的真实依赖能力。\n\n")
                .append("## 9. 后续动作\n\n")
                .append("- 优先修复首个 P0 失败链路；修复后要求该 case 通过、全量测试通过且 baseline 无新增回归。\n\n")
                .append("## 附录\n\n")
                .append("- 原始 JSON：`report.json`；CSV：`case-results.csv`；图像：`result-summary.svg`。\n")
                .append("- 运行命令：`mvn -Dtest=AgentEvaluationIT -Dagent.eval.enabled=true test`。\n\n")
                .append("| Case | Group | Result | Violations |\n")
                .append("|---|---|---|---|\n");
        for (AgentEvalCaseResult result : report.results()) {
            value.append("| ").append(result.caseId())
                    .append(" | ").append(result.group())
                    .append(" | ").append(result.passed() ? "PASS" : "FAIL")
                    .append(" | ").append(escapeMarkdown(String.join("; ", result.violations())))
                    .append(" |\n");
        }
        return value.toString();
    }

    private static String groupTable(AgentEvalReport report) {
        StringBuilder out = new StringBuilder("| 分组 | 通过 | 总数 | 通过率 |\n|---|---:|---:|---:|\n");
        report.results().stream().map(AgentEvalCaseResult::group).distinct().forEach(group -> {
            long total = report.results().stream().filter(r -> r.group().equals(group)).count();
            long passed = report.results().stream().filter(r -> r.group().equals(group) && r.passed()).count();
            out.append("| ").append(group).append(" | ").append(passed).append(" | ")
                    .append(total).append(" | ").append(rate(passed, total)).append(" |\n");
        });
        return out.toString();
    }

    private static String failureChains(AgentEvalReport report) {
        StringBuilder out = new StringBuilder();
        report.results().stream().filter(r -> !r.passed())
                .sorted(java.util.Comparator.comparing(r -> !"P0".equals(r.priority())))
                .forEach(r -> out.append("### ").append(r.priority()).append(" ").append(r.caseId()).append("\n\n")
                        .append("`输入契约 → Agent 实际行为 → 契约违例 → ")
                        .append("P0".equals(r.priority()) ? "发布阻断" : "非阻断失败")
                        .append("`\n\n- ").append(String.join("\n- ", r.violations())).append("\n\n"));
        return out.length() == 0 ? "- 无失败。\n" : out.toString();
    }

    private static int p0Failures(AgentEvalReport report) {
        return (int) report.results().stream().filter(r -> "P0".equals(r.priority()) && !r.passed()).count();
    }

    private static String p0Rate(AgentEvalReport report) {
        long total = report.results().stream().filter(r -> "P0".equals(r.priority())).count();
        long passed = report.results().stream().filter(r -> "P0".equals(r.priority()) && r.passed()).count();
        return rate(passed, total);
    }

    private static String forbiddenRate(AgentEvalReport report) {
        long count = report.results().stream().filter(r -> r.violations().stream()
                .anyMatch(v -> v.startsWith("forbidden_tool"))).count();
        return rate(count, report.totalCases());
    }

    private static String topRisk(AgentEvalReport report) {
        return report.results().stream().filter(r -> !r.passed())
                .sorted(java.util.Comparator.comparing(r -> !"P0".equals(r.priority())))
                .findFirst().map(r -> r.caseId() + " — " + String.join("; ", r.violations()))
                .orElse("未发现失败。");
    }

    private static String rate(long numerator, long denominator) {
        return denominator == 0 ? "N/A" : String.format(java.util.Locale.ROOT,
                "%.2f%%", numerator * 100.0 / denominator);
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

    private static String svg(AgentEvalReport report) {
        int passedWidth = report.totalCases() == 0 ? 0 : report.passedCases() * 600 / report.totalCases();
        return """
                <svg xmlns="http://www.w3.org/2000/svg" width="760" height="180" viewBox="0 0 760 180" role="img">
                  <title>Agent Eval deterministic result summary</title>
                  <rect width="760" height="180" fill="#ffffff"/>
                  <text x="30" y="35" font-family="sans-serif" font-size="18">Deterministic Eval — %d/%d passed</text>
                  <rect x="30" y="65" width="600" height="34" rx="5" fill="#e5e7eb"/>
                  <rect x="30" y="65" width="%d" height="34" rx="5" fill="#16a34a"/>
                  <text x="650" y="88" font-family="sans-serif" font-size="15">%.2f%%</text>
                  <text x="30" y="135" font-family="sans-serif" font-size="14" fill="#b91c1c">P0 failures: %d · total failures: %d</text>
                </svg>
                """.formatted(report.passedCases(), report.totalCases(), passedWidth,
                report.totalCases() == 0 ? 0 : report.passedCases() * 100.0 / report.totalCases(),
                p0Failures(report), report.failedCases());
    }

    private static String csv(AgentEvalReport report) {
        StringBuilder value = new StringBuilder("caseId,group,priority,passed,violations\n");
        for (AgentEvalCaseResult result : report.results()) {
            value.append(csvValue(result.caseId())).append(',')
                    .append(csvValue(result.group())).append(',')
                    .append(csvValue(result.priority())).append(',')
                    .append(result.passed()).append(',')
                    .append(csvValue(String.join("; ", result.violations())))
                    .append('\n');
        }
        return value.toString();
    }

    private static String escapeMarkdown(String value) {
        return value.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    private static String csvValue(String value) {
        String safe = value != null ? value : "";
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    public record ReportPaths(Path json, Path markdown, Path csv, Path chart) {
    }
}
