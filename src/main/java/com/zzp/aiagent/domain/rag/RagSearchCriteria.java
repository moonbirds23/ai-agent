package com.zzp.aiagent.domain.rag;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Collections;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record RagSearchCriteria(
        String query,
        String category,
        List<String> tags,
        List<String> styleHints,
        List<String> colorHints,
        List<String> compositionHints,
        Boolean favoritedOnly,
        String referenceMode,
        int candidateSize,
        int finalTopK,
        double minVectorScore,
        List<String> excludeTerms
) {
    public RagSearchCriteria {
        tags = tags != null ? tags : Collections.emptyList();
        styleHints = styleHints != null ? styleHints : Collections.emptyList();
        colorHints = colorHints != null ? colorHints : Collections.emptyList();
        compositionHints = compositionHints != null ? compositionHints : Collections.emptyList();
        excludeTerms = excludeTerms != null ? excludeTerms : Collections.emptyList();
    }

    /** Backward-compatible 11-arg constructor used by existing tests and gallery-v1 cases.jsonl. */
    public RagSearchCriteria(
            String query,
            String category,
            List<String> tags,
            List<String> styleHints,
            List<String> colorHints,
            List<String> compositionHints,
            Boolean favoritedOnly,
            String referenceMode,
            int candidateSize,
            int finalTopK,
            double minVectorScore) {
        this(query, category, tags, styleHints, colorHints, compositionHints,
                favoritedOnly, referenceMode, candidateSize, finalTopK, minVectorScore,
                Collections.emptyList());
    }
}
