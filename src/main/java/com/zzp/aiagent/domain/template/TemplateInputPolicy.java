package com.zzp.aiagent.domain.template;

import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 个人风格模板的输入策略：长度、空白、尺寸枚举、基础危险输入。
 *
 * <p>这是「写入前」的基本检查，不构成内容安全审核。真正生成时仍必须把
 * <b>合并后的最终 prompt</b> 交给 core TMS（{@code scene=AI_PROMPT}），
 * 审核 PASS 后才允许额度预占与供应商调用。
 *
 * <p>危险输入的判定刻意保守且可解释，只拦截两类明显问题：
 * <ol>
 *   <li><b>结构注入</b>：会破坏 prompt 装配或模板渲染语法的字符序列
 *       （{@code {{ }}}、{@code ${}}、{@code #{}}、{@code <% %>}、结束标签）；</li>
 *   <li><b>指令覆盖</b>：常见的「忽略之前指令 / 系统提示词 / 越狱」话术。</li>
 * </ol>
 * 另外统一拒绝控制字符与不可见/Bidi 字符，避免审核与展示看到不同内容。
 */
public final class TemplateInputPolicy {

    /** 模板名称长度上限（与 DDL {@code varchar(50)} 一致）。 */
    public static final int NAME_MAX_LENGTH = 50;

    /** 正向 prompt 长度上限（与 DDL {@code varchar(2000)} 一致）。 */
    public static final int PROMPT_MAX_LENGTH = 2000;

    /** 负向 prompt 长度上限（与 DDL {@code varchar(1000)} 一致）。 */
    public static final int NEGATIVE_PROMPT_MAX_LENGTH = 1000;

    /** 尺寸字段长度上限（与 DDL {@code varchar(32)} 一致）。 */
    public static final int DIMENSIONS_MAX_LENGTH = 32;

    /**
     * 应用真实支持的尺寸枚举。
     *
     * <p>与供应商侧一致：正方形 {@code 1024x1024}、横版 {@code 1344x768}、竖版 {@code 768x1344}。
     * 与 DDL 的 {@code user_style_template_dimensions_allowed} 约束保持同一集合。
     */
    public static final Set<String> ALLOWED_DIMENSIONS = Set.of("1024x1024", "1344x768", "768x1344");

    /** 结构注入序列：会破坏 prompt 装配或下游模板渲染。 */
    private static final List<String> STRUCTURE_INJECTION = List.of(
            "{{", "}}", "${", "#{", "<%", "%>", "</", "<|", "|>");

    /** 指令覆盖话术：小写后做子串匹配。 */
    private static final List<String> INSTRUCTION_OVERRIDE = List.of(
            "ignore previous", "ignore all previous", "ignore the previous", "ignore above",
            "disregard previous", "forget previous", "system prompt", "developer message",
            "jailbreak", "越狱", "忽略以上", "忽略上述", "忽略之前", "忽略前面", "忘掉以上", "系统提示词");

    private TemplateInputPolicy() {
    }

    /** 校验并归一化模板名称。 */
    public static String requireName(String raw) {
        String value = requireText(raw, "模板名称", NAME_MAX_LENGTH, false);
        rejectDangerous("模板名称", value);
        return value;
    }

    /** 校验并归一化正向 prompt。 */
    public static String requirePrompt(String raw) {
        String value = requireText(raw, "模板 prompt", PROMPT_MAX_LENGTH, true);
        rejectDangerous("模板 prompt", value);
        return value;
    }

    /** 校验并归一化可空负向 prompt；空白一律归一为 {@code null}。 */
    public static String optionalNegativePrompt(String raw) {
        String value = optionalText(raw, "负向 prompt", NEGATIVE_PROMPT_MAX_LENGTH, true);
        if (value != null) {
            rejectDangerous("负向 prompt", value);
        }
        return value;
    }

    /**
     * 校验并归一化可空建议尺寸；空白一律归一为 {@code null}，其余必须落在
     * {@link #ALLOWED_DIMENSIONS} 内（大小写与首尾空格不敏感，统一存小写）。
     */
    public static String optionalDimensions(String raw) {
        String value = optionalText(raw, "建议尺寸", DIMENSIONS_MAX_LENGTH, false);
        if (value == null) {
            return null;
        }
        String normalized = value.toLowerCase(Locale.ROOT);
        if (!ALLOWED_DIMENSIONS.contains(normalized)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    "建议尺寸不在支持范围内: " + raw + "，允许值 " + sortedDimensions());
        }
        return normalized;
    }

    /**
     * 基础危险输入检查（只校验，不归一化）。供创建/修改与「生成前再校验一遍模板内容」复用。
     *
     * @throws BusinessException {@link ErrorCode#PARAMS_ERROR} 命中结构注入、指令覆盖、控制字符
     */
    public static void rejectDangerous(String field, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        String lowered = value.toLowerCase(Locale.ROOT);
        for (String marker : STRUCTURE_INJECTION) {
            if (value.contains(marker)) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR,
                        field + "包含不允许的结构字符: " + marker);
            }
        }
        for (String marker : INSTRUCTION_OVERRIDE) {
            if (lowered.contains(marker)) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR,
                        field + "包含不允许的指令覆盖内容");
            }
        }
    }

    /**
     * 名称去重键：trim + 小写。
     *
     * <p>必须与 DDL 唯一索引 {@code (owner_user_id, lower(name)) WHERE deleted_at IS NULL}
     * 完全同口径：库里存的 name 已经 trim 过，所以 {@code lower(name)} 等价于本方法结果。
     * 这里刻意不做内部空白折叠，否则预检会漏掉索引真正拦截的重名。
     */
    public static String nameKey(String name) {
        if (name == null) {
            return "";
        }
        return name.trim().toLowerCase(Locale.ROOT);
    }

    /** 允许尺寸的稳定顺序，用于错误提示与文档展示。 */
    public static List<String> sortedDimensions() {
        return ALLOWED_DIMENSIONS.stream().sorted().toList();
    }

    private static String requireText(String raw, String field, int maxLength, boolean allowLineBreaks) {
        String value = trim(raw);
        if (value == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, field + "不能为空");
        }
        if (value.length() > maxLength) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    field + "长度不能超过 " + maxLength + " 字符");
        }
        rejectIllegalCharacters(field, value, allowLineBreaks);
        return value;
    }

    private static String optionalText(String raw, String field, int maxLength, boolean allowLineBreaks) {
        String value = trim(raw);
        if (value == null) {
            return null;
        }
        if (value.length() > maxLength) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    field + "长度不能超过 " + maxLength + " 字符");
        }
        rejectIllegalCharacters(field, value, allowLineBreaks);
        return value;
    }

    private static String trim(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        return value.isEmpty() ? null : value;
    }

    /**
     * 零宽、Bidi 等不可见字符：审核、展示与拼装看到的文本必须一致。
     */
    private static boolean isInvisible(char value) {
        int code = value;
        return code == 0x00AD
                || code == 0x200B || code == 0x200C || code == 0x200D
                || code == 0x200E || code == 0x200F
                || (code >= 0x202A && code <= 0x202E)
                || (code >= 0x2066 && code <= 0x2069)
                || code == 0xFEFF;
    }

    private static void rejectIllegalCharacters(String field, String value, boolean allowLineBreaks) {
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (allowLineBreaks && (current == 0x0A || current == 0x0D || current == 0x09)) {
                continue;
            }
            if (Character.isISOControl(current) || isInvisible(current)) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR,
                        field + "包含不允许的控制字符或不可见字符");
            }
        }
    }
}
