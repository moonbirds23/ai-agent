package com.zzp.aiagent.service;

import com.zzp.aiagent.domain.template.StyleTemplateRef;
import com.zzp.aiagent.domain.template.StyleTemplateView;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * 系统模板（YAML）与个人模板（ai V4）的统一只读入口。
 *
 * <p>把两套来源合成同一种 {@link StyleTemplateView}，外部只需要一个 {@code ref}：
 * {@code system:<code>} 或 {@code user:<uuid>}。列表按 {@code source=all|system|mine} 过滤，
 * 解析（生成引用）永远 owner-scoped，并且拒绝停用与已删除的个人模板。
 *
 * <p>本类不写数据库，也不做审核：它只负责「这个引用能不能用、内容是什么」。
 */
@Service
@Profile("!test")
public class StyleTemplateCatalog {

    /** 列表过滤：系统模板 + 本人模板。 */
    public static final String SOURCE_ALL = "all";
    /** 列表过滤：仅系统模板。 */
    public static final String SOURCE_SYSTEM = "system";
    /** 列表过滤：仅本人模板（含停用项，便于重新启用）。 */
    public static final String SOURCE_MINE = "mine";

    private final StyleTemplateService systemTemplates;
    private final UserStyleTemplateService userTemplates;

    public StyleTemplateCatalog(StyleTemplateService systemTemplates,
                                UserStyleTemplateService userTemplates) {
        this.systemTemplates = systemTemplates;
        this.userTemplates = userTemplates;
    }

    /**
     * 统一列表。
     *
     * @param ownerUserId 当前登录用户
     * @param source      {@code all}/{@code system}/{@code mine}，null 或空白按 {@code all}
     * @throws BusinessException source 非法
     */
    public List<StyleTemplateView> list(long ownerUserId, String source) {
        String normalized = normalizeSource(source);
        List<StyleTemplateView> views = new ArrayList<>();
        if (!SOURCE_MINE.equals(normalized)) {
            views.addAll(listSystem());
        }
        if (!SOURCE_SYSTEM.equals(normalized)) {
            views.addAll(listMine(ownerUserId));
        }
        return List.copyOf(views);
    }

    /** 系统模板统一视图（全部可读、editable=false）。 */
    public List<StyleTemplateView> listSystem() {
        return systemTemplates.listAll().stream()
                .filter(Objects::nonNull)
                .map(StyleTemplateView::fromSystem)
                .toList();
    }

    /** 本人模板统一视图（含停用项），按最近更新倒序。 */
    public List<StyleTemplateView> listMine(long ownerUserId) {
        return userTemplates.listMine(ownerUserId).stream()
                .map(StyleTemplateView::fromUser)
                .toList();
    }

    /**
     * 解析生成期使用的模板引用。
     *
     * <p>非法形状、未知系统 code、他人 UUID、已删除、停用一律返回 {@link Optional#empty()}：
     * 调用方不得把「空」翻译成「存在但无权」，否则可以枚举他人模板。
     */
    public Optional<StyleTemplateView> resolve(long ownerUserId, String rawRef) {
        return StyleTemplateRef.tryParse(rawRef).flatMap(ref -> resolve(ownerUserId, ref));
    }

    /** 已解析引用的解析；{@code user:} 引用只查本人且只查启用项。 */
    public Optional<StyleTemplateView> resolve(long ownerUserId, StyleTemplateRef ref) {
        if (ref == null) {
            return Optional.empty();
        }
        if (ref.kind() == StyleTemplateRef.Kind.SYSTEM) {
            return systemTemplates.getByCode(ref.code()).map(StyleTemplateView::fromSystem);
        }
        return userTemplates.findEnabled(ownerUserId, ref.id()).map(StyleTemplateView::fromUser);
    }

    /** 归一化 source；空值按 all。 */
    public static String normalizeSource(String source) {
        if (source == null || source.isBlank()) {
            return SOURCE_ALL;
        }
        String normalized = source.trim().toLowerCase(Locale.ROOT);
        if (!SOURCE_ALL.equals(normalized) && !SOURCE_SYSTEM.equals(normalized)
                && !SOURCE_MINE.equals(normalized)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    "source 只支持 all/system/mine，收到: " + source);
        }
        return normalized;
    }
}
