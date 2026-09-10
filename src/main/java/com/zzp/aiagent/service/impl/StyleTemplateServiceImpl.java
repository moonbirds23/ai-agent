package com.zzp.aiagent.service.impl;

import com.zzp.aiagent.domain.template.StyleTemplateProperties;
import com.zzp.aiagent.domain.template.StyleTemplate;
import com.zzp.aiagent.domain.template.StyleTemplateRef;
import com.zzp.aiagent.domain.template.UserStyleTemplate;
import com.zzp.aiagent.service.StyleTemplateService;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Service
@Profile("!test")
public class StyleTemplateServiceImpl implements StyleTemplateService {

    private final List<StyleTemplate> templates;

    public StyleTemplateServiceImpl(StyleTemplateProperties properties) {
        this.templates = properties.getStyles();
    }

    @Override
    public List<StyleTemplate> listAll() {
        return templates;
    }

    /**
     * 按编码精确查找。
     *
     * <p>过渡期兼容（邀请制 Alpha T3）：同时接受裸系统 code（{@code ppt-business-flat}）与带前缀的
     * 规范引用（{@code system:ppt-business-flat}），大小写不敏感。{@code user:} 引用不属于系统模板，
     * 一律返回 empty，由 {@code StyleTemplateCatalog} 转到 owner-scoped 的个人模板服务。
     */
    @Override
    public Optional<StyleTemplate> getByCode(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        String normalized = code.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith(UserStyleTemplate.REF_PREFIX)) {
            return Optional.empty();
        }
        if (normalized.startsWith(StyleTemplateRef.SYSTEM_PREFIX)) {
            normalized = normalized.substring(StyleTemplateRef.SYSTEM_PREFIX.length());
        }
        if (normalized.isBlank()) {
            return Optional.empty();
        }
        String target = normalized;
        return templates.stream()
                .filter(t -> t.code() != null && t.code().toLowerCase(Locale.ROOT).equals(target))
                .findFirst();
    }

    @Override
    public Optional<StyleTemplate> match(String userInput) {
        if (userInput == null || userInput.isBlank()) {
            return Optional.empty();
        }
        String[] words = userInput.split("[\\s，,。！？!?]+");

        StyleTemplate bestMatch = null;
        int bestScore = 0;

        for (StyleTemplate template : templates) {
            int score = 0;
            List<String> keywords = template.keywords();
            if (keywords == null || keywords.isEmpty()) {
                continue;
            }
            for (String word : words) {
                if (word.isBlank()) {
                    continue;
                }
                for (String keyword : keywords) {
                    if (keyword.contains(word) || word.contains(keyword)) {
                        score++;
                    }
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestMatch = template;
            }
        }

        return Optional.ofNullable(bestMatch);
    }
}
