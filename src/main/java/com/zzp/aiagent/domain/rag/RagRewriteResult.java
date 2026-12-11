package com.zzp.aiagent.domain.rag;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Collections;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record RagRewriteResult(
        String searchQuery,
        String category,
        List<String> tags,
        List<String> styleHints,
        List<String> colorHints,
        List<String> compositionHints,
        String referenceMode,
        String templateHint,
        List<String> excludeTerms
) {
    public RagRewriteResult {
        tags = tags != null ? tags : Collections.emptyList();
        styleHints = styleHints != null ? styleHints : Collections.emptyList();
        colorHints = colorHints != null ? colorHints : Collections.emptyList();
        compositionHints = compositionHints != null ? compositionHints : Collections.emptyList();
        excludeTerms = excludeTerms != null ? excludeTerms : Collections.emptyList();
    }

    /** Backward-compatible 8-arg constructor. */
    public RagRewriteResult(
            String searchQuery,
            String category,
            List<String> tags,
            List<String> styleHints,
            List<String> colorHints,
            List<String> compositionHints,
            String referenceMode,
            String templateHint) {
        this(searchQuery, category, tags, styleHints, colorHints, compositionHints,
                referenceMode, templateHint, Collections.emptyList());
    }

    public static RagRewriteResult fallback(String originalQuery) {
        return new RagRewriteResult(
                originalQuery, null, Collections.emptyList(),
                Collections.emptyList(), Collections.emptyList(),
                Collections.emptyList(), null, null, Collections.emptyList());
    }

    public static RagRewriteResult fallback(String originalQuery, List<String> excludeTerms) {
        return new RagRewriteResult(
                originalQuery, null, Collections.emptyList(),
                Collections.emptyList(), Collections.emptyList(),
                Collections.emptyList(), null, null,
                excludeTerms != null ? excludeTerms : Collections.emptyList());
    }
}
