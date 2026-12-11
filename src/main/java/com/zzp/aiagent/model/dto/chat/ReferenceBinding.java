package com.zzp.aiagent.model.dto.chat;

import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 参考图绑定：把一张参考图 ID 与它在本次生成中承担的角色关联起来。
 *
 * <p>Stage G 冻结语义（见 {@code docs/api-contract.md}）：
 * <ul>
 *   <li>邀请制 Alpha 只开放 {@code SUBJECT} / {@code STYLE} 两个值（T4 角色收敛）；
 *       {@code COLOR} / {@code COMPOSITION} 视为非法值，即使历史草稿或旧客户端仍会提交；</li>
 *   <li>{@code referenceBindings} 必须与 {@code referencePictureIds} 一一对应且 ID 集合完全一致；</li>
 *   <li>未传 bindings 时第一张默认 {@code SUBJECT}，其余默认 {@code STYLE}；</li>
 *   <li>1~3 张是产品输入上限，空 ID 与重复 ID 一律拒绝。</li>
 * </ul>
 *
 * <p>本类只做契约形状校验，不做授权、审核、额度等编排（那是 G4.4 的职责）。
 */
@Schema(description = "参考图绑定")
public record ReferenceBinding(
        @Schema(description = "参考图 ID", example = "1024")
        Long pictureId,

        @Schema(description = "参考角色: SUBJECT/STYLE", example = "SUBJECT")
        String role
) {

    public static final String ROLE_SUBJECT = "SUBJECT";
    public static final String ROLE_STYLE = "STYLE";
    /**
     * 已下线角色常量：{@code COLOR} / {@code COMPOSITION} 不再属于白名单，提交一律 {@code PARAMS_ERROR}。
     *
     * <p>常量保留只为兼容「读取历史绑定」的调用方（例如参考角色中文说明的 switch），
     * 任何写入/生成路径都必须先过 {@link #ALLOWED_ROLES}。
     */
    public static final String ROLE_COLOR = "COLOR";
    public static final String ROLE_COMPOSITION = "COMPOSITION";

    /** 参考生图输入上限，与 G0 冻结语义一致。 */
    public static final int MAX_REFERENCES = 3;

    /** 邀请制 Alpha 开放的 role 白名单：只有主体参考与风格参考。 */
    public static final Set<String> ALLOWED_ROLES = Set.of(ROLE_SUBJECT, ROLE_STYLE);

    /** role 是否在冻结白名单内（大小写与首尾空格不敏感）。 */
    public static boolean isAllowedRole(String role) {
        String normalized = normalizeRole(role);
        return normalized != null && ALLOWED_ROLES.contains(normalized);
    }

    /** 归一化 role：null/空白返回 {@code null}，否则去首尾空格并转大写。 */
    public static String normalizeRole(String role) {
        if (role == null || role.isBlank()) {
            return null;
        }
        return role.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * 校验并归一化参考图绑定。
     *
     * @param referencePictureIds 请求声明的参考图 ID（可为空，表示本次不使用参考图）
     * @param referenceBindings   请求携带的绑定（可为空，表示使用默认角色映射）
     * @return 与 {@code referencePictureIds} 一一对应、role 已归一化的不可变列表
     * @throws BusinessException 参数非法（数量、空 ID、重复 ID、role 白名单、集合不一致）
     */
    public static List<ReferenceBinding> validate(List<Long> referencePictureIds,
                                                  List<ReferenceBinding> referenceBindings) {
        List<Long> ids = referencePictureIds == null ? List.of() : referencePictureIds;

        if (ids.isEmpty()) {
            if (referenceBindings != null && !referenceBindings.isEmpty()) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR,
                        "未声明 referencePictureIds 时不得提交 referenceBindings");
            }
            return List.of();
        }

        if (ids.size() > MAX_REFERENCES) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考图不超过 " + MAX_REFERENCES + " 张");
        }

        Set<Long> uniqueIds = new HashSet<>();
        for (Long id : ids) {
            if (id == null || id <= 0) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考图 ID 必须为正整数");
            }
            if (!uniqueIds.add(id)) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考图 ID 不得重复");
            }
        }

        if (referenceBindings == null || referenceBindings.isEmpty()) {
            return defaultBindings(ids);
        }

        if (referenceBindings.size() != ids.size()) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    "referenceBindings 必须与 referencePictureIds 一一对应");
        }

        Set<Long> boundIds = new HashSet<>();
        List<ReferenceBinding> normalized = new ArrayList<>(referenceBindings.size());
        for (int index = 0; index < referenceBindings.size(); index++) {
            ReferenceBinding binding = referenceBindings.get(index);
            if (binding == null) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR, "referenceBindings 元素不能为空");
            }
            Long pictureId = binding.pictureId();
            if (pictureId == null || pictureId <= 0) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考图 ID 必须为正整数");
            }
            if (!uniqueIds.contains(pictureId)) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR,
                        "referenceBindings 含未在 referencePictureIds 中声明的参考图");
            }
            if (!boundIds.add(pictureId)) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考图 ID 不得重复");
            }
            normalized.add(new ReferenceBinding(pictureId,
                    resolveRole(binding.role(), index, "不支持的参考角色: " + binding.role())));
        }

        if (!boundIds.equals(uniqueIds)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    "referenceBindings 必须与 referencePictureIds 一一对应");
        }
        return List.copyOf(normalized);
    }

    /** 未传 bindings 时的默认角色映射：第一张 SUBJECT，其余 STYLE。 */
    private static List<ReferenceBinding> defaultBindings(List<Long> ids) {
        List<ReferenceBinding> bindings = new ArrayList<>(ids.size());
        for (int index = 0; index < ids.size(); index++) {
            bindings.add(new ReferenceBinding(ids.get(index), defaultRole(index)));
        }
        return List.copyOf(bindings);
    }

    private static String resolveRole(String role, int index, String errorMessage) {
        String normalized = normalizeRole(role);
        if (normalized == null) {
            return defaultRole(index);
        }
        if (!ALLOWED_ROLES.contains(normalized)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, errorMessage);
        }
        return normalized;
    }

    private static String defaultRole(int index) {
        return index == 0 ? ROLE_SUBJECT : ROLE_STYLE;
    }
}
