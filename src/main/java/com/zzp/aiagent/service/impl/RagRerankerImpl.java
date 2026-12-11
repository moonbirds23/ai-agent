package com.zzp.aiagent.service.impl;

import com.zzp.aiagent.domain.rag.RagCandidate;
import com.zzp.aiagent.domain.rag.RagProperties;
import com.zzp.aiagent.domain.rag.RagSearchCriteria;
import com.zzp.aiagent.service.RagReranker;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Multi-signal calibrated reranker that combines:
 * <ul>
 *   <li>Absolute calibrated semantic vector similarity (preserving cosine separation)</li>
 *   <li>BM25-saturated lexical keyword &amp; CJK bigram overlap</li>
 *   <li>Structured AI profile field alignment (subject / style / scene / colors / composition)</li>
 *   <li>Dual-channel RRF consensus bonus when both vector and lexical channels agree</li>
 *   <li>Explicit negative-constraint filtering ({@code excludeTerms})</li>
 * </ul>
 */
@Service
@Profile("!test")
public class RagRerankerImpl implements RagReranker {

    private static final double DUAL_CHANNEL_BONUS = 0.12;

    private final RagProperties ragProperties;

    public RagRerankerImpl(RagProperties ragProperties) {
        this.ragProperties = ragProperties;
    }

    @Override
    public List<RagCandidate> rerank(List<RagCandidate> candidates, RagSearchCriteria criteria) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }

        List<String> excludeTerms = HybridGalleryRetrieverImpl.collectExcludeTerms(criteria);
        List<RagCandidate> filtered = candidates.stream()
                .filter(c -> !HybridGalleryRetrieverImpl.matchesAnyExclusion(
                        c.picture(), c.profile(), excludeTerms))
                .toList();
        if (filtered.isEmpty()) {
            return List.of();
        }

        double maxKeyword = filtered.stream().mapToDouble(RagCandidate::keywordScore).max().orElse(0.0);
        double maxMetadata = filtered.stream().mapToDouble(RagCandidate::metadataScore).max().orElse(0.0);

        // Normalize weights safely in case configuration omits or zeros a component
        double wVec = Math.max(ragProperties.vectorWeight(), 0.0);
        double wKw = Math.max(ragProperties.keywordWeight(), 0.0);
        double wMeta = Math.max(ragProperties.metadataWeight(), 0.0);
        double wSum = wVec + wKw + wMeta;
        if (wSum <= 0.0) {
            wVec = 0.50;
            wKw = 0.25;
            wMeta = 0.25;
            wSum = 1.0;
        }
        final double nVec = wVec / wSum;
        final double nKw = wKw / wSum;
        final double nMeta = wMeta / wSum;

        int topK = criteria != null && criteria.finalTopK() > 0 ? criteria.finalTopK() : 5;

        return filtered.stream()
                .map(c -> {
                    // Keep absolute cosine scale [0, 1] rather than dividing by batch max,
                    // preventing weak noise hits from being inflated to 1.0.
                    double normVec = Math.max(0.0, Math.min(1.0, c.vectorScore()));
                    double normKw = maxKeyword > 0.0 ? Math.min(1.0, c.keywordScore() / Math.max(maxKeyword, 15.0)) : 0.0;
                    double normMeta = maxMetadata > 0.0 ? Math.min(1.0, c.metadataScore() / Math.max(maxMetadata, 15.0)) : 0.0;

                    boolean dualAgreement = (c.reasons() != null && c.reasons().contains("HYBRID_RRF"))
                            || (c.vectorScore() > 0.0 && c.keywordScore() >= 8.0);
                    double bonus = dualAgreement ? DUAL_CHANNEL_BONUS : 0.0;

                    double finalScore = normVec * nVec + normKw * nKw + normMeta * nMeta + bonus;
                    List<String> reasons = buildReasons(c, dualAgreement);
                    return new RagCandidate(
                            c.picture(), c.profile(),
                            c.vectorScore(), c.keywordScore(), c.metadataScore(),
                            finalScore, reasons);
                })
                .sorted((a, b) -> {
                    int cmp = Double.compare(b.finalScore(), a.finalScore());
                    return cmp != 0 ? cmp : Double.compare(b.vectorScore(), a.vectorScore());
                })
                .limit(topK)
                .toList();
    }

    private List<String> buildReasons(RagCandidate c, boolean dualAgreement) {
        List<String> reasons = new ArrayList<>();
        if (dualAgreement) reasons.add("双路召回一致");
        if (c.vectorScore() >= 0.6) reasons.add("语义高度匹配");
        else if (c.vectorScore() >= 0.4) reasons.add("语义相关");
        if (c.keywordScore() >= 20) reasons.add("关键词高度匹配");
        else if (c.keywordScore() >= 8) reasons.add("关键词部分匹配");
        if (c.metadataScore() >= 20) reasons.add("画像与元数据高度匹配");
        else if (c.metadataScore() >= 8) reasons.add("画像与元数据匹配");
        return reasons;
    }
}
