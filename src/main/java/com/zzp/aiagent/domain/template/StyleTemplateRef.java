package com.zzp.aiagent.domain.template;

import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 风格模板外部引用，形状固定为 {@code system:<code>} 或 {@code user:<uuid>}。
 *
 * <p>过渡期兼容：不含冒号的裸字符串按「旧系统 code」解析为 {@link Kind#SYSTEM}，
 * 只允许服务端在读取路径上兜底（例如 {@code styleTemplateCode=ppt-business-flat}），
 * 前端与新写入一律使用带前缀的规范值。
 *
 * <p>无法识别的形状（未知前缀、空 code、非 UUID、多个冒号）一律视为非法引用：
 * 读取路径返回 {@code empty}，写入/生成路径抛 {@link ErrorCode#PARAMS_ERROR}，
 * 绝不猜测、不回退到「按 name 匹配」。
 *
 * @param kind   模板来源
 * @param code   系统模板 code；{@link Kind#USER} 时为 null
 * @param id     个人模板 UUID；{@link Kind#SYSTEM} 时为 null
 * @param legacy 是否来自过渡期的裸系统 code
 */
public record StyleTemplateRef(Kind kind, String code, UUID id, boolean legacy) {

    /** 外部引用前缀：系统模板。 */
    public static final String SYSTEM_PREFIX = "system:";

    /** 系统模板 code 允许的字符集：小写字母、数字、短横线，2~64 字符。 */
    private static final Pattern SYSTEM_CODE = Pattern.compile("[a-z0-9][a-z0-9-]{1,63}");

    public enum Kind {
        /** 系统模板（YAML 只读）。 */
        SYSTEM,
        /** 个人模板（{@code ai.user_style_template}，可编辑）。 */
        USER
    }

    public static StyleTemplateRef system(String code) {
        String normalized = code == null ? null : code.trim().toLowerCase(Locale.ROOT);
        if (normalized == null || !SYSTEM_CODE.matcher(normalized).matches()) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "系统模板 code 非法");
        }
        return new StyleTemplateRef(Kind.SYSTEM, normalized, null, false);
    }

    public static StyleTemplateRef user(UUID id) {
        if (id == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "个人模板 ID 不能为空");
        }
        return new StyleTemplateRef(Kind.USER, null, id, false);
    }

    /**
     * 解析外部引用；无法识别的形状返回 {@link Optional#empty()}，不抛异常。
     *
     * <p>读取路径必须用本方法，把非法引用与「不存在」统一处理，避免给出存在性信号。
     */
    public static Optional<StyleTemplateRef> tryParse(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return Optional.empty();
        }

        int separator = value.indexOf(':');
        if (separator < 0) {
            // 过渡期兼容：裸系统 code。
            String code = value.toLowerCase(Locale.ROOT);
            return SYSTEM_CODE.matcher(code).matches()
                    ? Optional.of(new StyleTemplateRef(Kind.SYSTEM, code, null, true))
                    : Optional.empty();
        }

        String prefix = value.substring(0, separator).toLowerCase(Locale.ROOT);
        String rest = value.substring(separator + 1).trim();
        if (rest.isEmpty() || rest.indexOf(':') >= 0) {
            return Optional.empty();
        }
        if ("system".equals(prefix)) {
            String code = rest.toLowerCase(Locale.ROOT);
            return SYSTEM_CODE.matcher(code).matches()
                    ? Optional.of(new StyleTemplateRef(Kind.SYSTEM, code, null, false))
                    : Optional.empty();
        }
        if ("user".equals(prefix)) {
            try {
                return Optional.of(new StyleTemplateRef(Kind.USER, null, UUID.fromString(rest), false));
            } catch (IllegalArgumentException malformed) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * 与 {@link #tryParse(String)} 同语义，但非法时抛出 {@link ErrorCode#PARAMS_ERROR}。
     *
     * <p>写入路径使用：客户端提交的模板引用非法时必须显式报错，不能静默忽略。
     */
    public static StyleTemplateRef parse(String raw) {
        return tryParse(raw).orElseThrow(() -> new BusinessException(
                ErrorCode.PARAMS_ERROR, "模板引用必须是 system:<code> 或 user:<uuid>"));
    }

    /** 规范外部引用值；写入响应与日志一律使用该值，不使用裸 code。 */
    public String value() {
        return kind == Kind.SYSTEM ? SYSTEM_PREFIX + code : UserStyleTemplate.REF_PREFIX + id;
    }

    @Override
    public String toString() {
        return value();
    }
}
