package com.zzp.aiagent.service.impl;

import com.zzp.aiagent.domain.rag.RagCandidate;
import com.zzp.aiagent.domain.rag.RagProperties;
import com.zzp.aiagent.domain.rag.RagSearchCriteria;
import com.zzp.aiagent.domain.vector.VectorSearchHit;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.manager.VectorIndexService;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.model.entity.PictureAiProfile;
import com.zzp.aiagent.repository.GalleryPictureRepository;
import com.zzp.aiagent.service.HybridGalleryRetriever;
import com.zzp.aiagent.service.PictureAiProfileService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * True hybrid gallery retriever combining PGVector semantic recall with lexical keyword recall
 * via Reciprocal Rank Fusion (RRF, k=60), single-pass authorized profile batching, and
 * explicit negative-constraint exclusion filtering.
 */
@Service
@Profile("!test")
@Slf4j
public class HybridGalleryRetrieverImpl implements HybridGalleryRetriever {

    private static final int MAX_OVER_SAMPLE = 50;
    private static final double RRF_K = 60.0;
    private static final double RRF_VECTOR_WEIGHT = 1.0;
    private static final double RRF_KEYWORD_WEIGHT = 0.85;

    private final VectorIndexService vectorIndexService;
    private final GalleryPictureRepository galleryRepository;
    private final PictureAiProfileService profileService;
    private final RagProperties ragProperties;

    public HybridGalleryRetrieverImpl(VectorIndexService vectorIndexService,
                                      GalleryPictureRepository galleryRepository,
                                      PictureAiProfileService profileService,
                                      RagProperties ragProperties) {
        this.vectorIndexService = vectorIndexService;
        this.galleryRepository = galleryRepository;
        this.profileService = profileService;
        this.ragProperties = ragProperties;
    }

    @Override
    public List<RagCandidate> retrieve(RagSearchCriteria criteria) {
        String rawQuery = criteria.query();
        if (rawQuery == null || rawQuery.isBlank()) {
            return List.of();
        }

        List<String> excludeTerms = collectExcludeTerms(criteria);
        String cleanQuery = RagQueryRewriteServiceImpl.stripExclusionClauses(rawQuery);
        int oversample = Math.min(Math.max(criteria.candidateSize() * 2, 20), MAX_OVER_SAMPLE);

        // Channel 1: Semantic Vector Recall
        List<VectorSearchHit> vectorHits = List.of();
        boolean vectorFailed = false;
        try {
            vectorHits = vectorIndexService.search(cleanQuery, oversample, criteria.minVectorScore());
        } catch (BusinessException e) {
            vectorFailed = true;
            log.warn("[Hybrid] 向量检索失败，继续使用关键词通道 queryLength={}: {}",
                    cleanQuery.length(), e.getMessage());
        }

        // Channel 2: Lexical / Keyword Recall (always runs alongside vector for true Hybrid RRF)
        List<GalleryPicture> keywordPics = runLexicalRecall(cleanQuery, criteria, oversample);

        if (vectorHits.isEmpty() && keywordPics.isEmpty()) {
            return List.of();
        }

        // Collect all unique candidate IDs and compute RRF ranks
        Map<Long, Double> vectorScoreById = new LinkedHashMap<>();
        Map<Long, Integer> vectorRankById = new LinkedHashMap<>();
        int vRank = 1;
        for (VectorSearchHit hit : vectorHits) {
            if (hit != null && hit.pictureId() != null && !vectorRankById.containsKey(hit.pictureId())) {
                vectorRankById.put(hit.pictureId(), vRank++);
                vectorScoreById.put(hit.pictureId(), hit.vectorScore() != null ? hit.vectorScore() : 0.0);
            }
        }

        Map<Long, GalleryPicture> pictureMap = new LinkedHashMap<>();
        Map<Long, Integer> keywordRankById = new LinkedHashMap<>();
        int kRank = 1;
        for (GalleryPicture pic : keywordPics) {
            if (pic != null && pic.id() != null && !keywordRankById.containsKey(pic.id())) {
                keywordRankById.put(pic.id(), kRank++);
                pictureMap.put(pic.id(), pic);
            }
        }

        // Only fetch picture metadata for vector-only IDs not already returned by keyword recall
        List<Long> missingVectorIds = vectorRankById.keySet().stream()
                .filter(id -> !pictureMap.containsKey(id))
                .toList();
        if (!missingVectorIds.isEmpty()) {
            try {
                for (GalleryPicture pic : galleryRepository.findByIds(missingVectorIds)) {
                    if (pic != null && pic.id() != null) {
                        pictureMap.put(pic.id(), pic);
                    }
                }
            } catch (Exception e) {
                log.warn("[Hybrid] 批量加载向量候选图片失败，仅保留关键词候选: {}", e.getMessage());
            }
        }

        if (pictureMap.isEmpty()) {
            return List.of();
        }

        // Single batched profile load reusing already-authorized picture snapshots (zero duplicate core.authorize)
        List<GalleryPicture> authorizedPics = new ArrayList<>(pictureMap.values());
        Map<Long, PictureAiProfile> profileMap = new LinkedHashMap<>();
        try {
            for (PictureAiProfile profile : profileService.listByAuthorizedPictures(authorizedPics)) {
                if (profile != null && profile.pictureId() != null) {
                    profileMap.put(profile.pictureId(), profile);
                }
            }
        } catch (Exception e) {
            log.debug("[Hybrid] 批量加载画像失败: {}", e.getMessage());
        }

        // Fuse candidates via RRF + rich lexical/profile scoring + negative constraint exclusion
        List<String> queryTokens = extractSearchTokens(cleanQuery);
        Set<Long> allIds = new LinkedHashSet<>();
        allIds.addAll(vectorRankById.keySet());
        allIds.addAll(keywordRankById.keySet());

        List<RagCandidate> candidates = new ArrayList<>();
        for (Long id : allIds) {
            GalleryPicture pic = pictureMap.get(id);
            if (pic == null) continue;
            if (Boolean.TRUE.equals(criteria.favoritedOnly()) && !Boolean.TRUE.equals(pic.favorited())) {
                continue;
            }
            PictureAiProfile profile = profileMap.get(id);
            if (matchesAnyExclusion(pic, profile, excludeTerms)) {
                continue;
            }

            Integer vr = vectorRankById.get(id);
            Integer kr = keywordRankById.get(id);
            double vectorScore = vectorScoreById.getOrDefault(id, 0.0);

            double rrfScore = 0.0;
            if (vr != null) rrfScore += RRF_VECTOR_WEIGHT / (RRF_K + vr);
            if (kr != null) rrfScore += RRF_KEYWORD_WEIGHT / (RRF_K + kr);

            double lexicalScore = computeKeywordScore(pic, profile, criteria, queryTokens, kr);
            double metadataScore = computeMetadataScore(pic, profile, criteria, queryTokens);

            List<String> tags = new ArrayList<>();
            if (vr != null && kr != null) {
                tags.add("HYBRID_RRF");
            } else if (kr != null && (vectorFailed || vectorHits.isEmpty())) {
                tags.add("关键词回退");
            } else if (kr != null) {
                tags.add("KEYWORD");
            } else {
                tags.add("VECTOR");
            }

            candidates.add(new RagCandidate(
                    pic, profile,
                    vectorScore, lexicalScore, metadataScore,
                    rrfScore, List.copyOf(tags)));
        }

        // Order initial candidates by RRF score descending (tie-break by vectorScore)
        candidates.sort((a, b) -> {
            int cmp = Double.compare(b.finalScore(), a.finalScore());
            return cmp != 0 ? cmp : Double.compare(b.vectorScore(), a.vectorScore());
        });

        int cap = Math.max(criteria.candidateSize(), criteria.finalTopK());
        if (candidates.size() > cap) {
            candidates = new ArrayList<>(candidates.subList(0, cap));
        }

        log.info("[Hybrid] RRF检索完成 queryLength={} vectorHits={} keywordHits={} fusedCandidates={}",
                cleanQuery.length(), vectorHits.size(), keywordPics.size(), candidates.size());
        return candidates;
    }

    private List<GalleryPicture> runLexicalRecall(String cleanQuery, RagSearchCriteria criteria, int limit) {
        Map<Long, GalleryPicture> merged = new LinkedHashMap<>();
        int perQueryLimit = Math.max(criteria.finalTopK() * 2, 10);

        List<String> probeTerms = new ArrayList<>();
        probeTerms.add(cleanQuery);
        if (criteria.tags() != null) {
            for (String t : criteria.tags()) {
                if (t != null && !t.isBlank() && probeTerms.size() < 4) {
                    probeTerms.add(t.trim());
                }
            }
        }
        // Add 2-char CJK / word sub-terms when full phrase is multi-word or >= 4 CJK chars
        for (String sub : extractSearchTokens(cleanQuery)) {
            if (probeTerms.size() >= 5) break;
            if (sub.length() >= 2 && !probeTerms.contains(sub)) {
                probeTerms.add(sub);
            }
        }

        for (String term : probeTerms) {
            if (merged.size() >= limit) break;
            try {
                List<GalleryPicture> found = galleryRepository.searchByKeyword(term, perQueryLimit);
                if (found != null) {
                    for (GalleryPicture pic : found) {
                        if (pic != null && pic.id() != null) {
                            merged.putIfAbsent(pic.id(), pic);
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("[Hybrid] 关键词子查询失败 termLength={}: {}", term.length(), e.getMessage());
            }
        }
        return new ArrayList<>(merged.values());
    }

    static List<String> collectExcludeTerms(RagSearchCriteria criteria) {
        Set<String> merged = new LinkedHashSet<>();
        if (criteria.excludeTerms() != null) {
            for (String t : criteria.excludeTerms()) {
                if (t != null && !t.isBlank()) merged.add(t.trim().toLowerCase(Locale.ROOT));
            }
        }
        for (String inline : RagQueryRewriteServiceImpl.extractExcludeTerms(criteria.query())) {
            merged.add(inline.toLowerCase(Locale.ROOT));
        }
        return new ArrayList<>(merged);
    }

    static boolean matchesAnyExclusion(GalleryPicture pic, PictureAiProfile profile, List<String> excludeTerms) {
        if (excludeTerms == null || excludeTerms.isEmpty()) {
            return false;
        }
        String haystack = buildSearchableText(pic, profile);
        for (String ex : excludeTerms) {
            if (!ex.isBlank() && haystack.contains(ex)) {
                return true;
            }
        }
        return false;
    }

    static String buildSearchableText(GalleryPicture pic, PictureAiProfile profile) {
        StringBuilder sb = new StringBuilder();
        if (pic != null) {
            appendLower(sb, pic.name());
            appendLower(sb, pic.introduction());
            appendLower(sb, pic.category());
            if (pic.tags() != null) {
                for (String t : pic.tags()) appendLower(sb, t);
            }
        }
        if (profile != null) {
            appendLower(sb, profile.subject());
            appendLower(sb, profile.scene());
            appendLower(sb, profile.style());
            appendLower(sb, profile.colors());
            appendLower(sb, profile.composition());
            appendLower(sb, profile.lighting());
            appendLower(sb, profile.mood());
            appendLower(sb, profile.indexText());
        }
        return sb.toString();
    }

    private static void appendLower(StringBuilder sb, String value) {
        if (value != null && !value.isBlank()) {
            sb.append(' ').append(value.toLowerCase(Locale.ROOT));
        }
    }

    /**
     * Tokenizes mixed Chinese/English queries into word tokens plus CJK bigrams so lexical
     * overlap works reliably without external morphological analyzers.
     */
    static List<String> extractSearchTokens(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        Set<String> tokens = new LinkedHashSet<>();
        String normalized = query.toLowerCase(Locale.ROOT).trim();
        for (String part : normalized.split("[\\s,，。、;；:：!！?？/|+\\-_()（）\\[\\]]+")) {
            if (part.isBlank()) continue;
            if (part.length() >= 2) {
                tokens.add(part);
            }
            // Extract contiguous CJK chunks into 2-char overlapping bigrams
            StringBuilder cjk = new StringBuilder();
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c >= 0x4E00 && c <= 0x9FFF) {
                    cjk.append(c);
                } else {
                    addCjkBigrams(cjk, tokens);
                    cjk.setLength(0);
                }
            }
            addCjkBigrams(cjk, tokens);
        }
        return new ArrayList<>(tokens);
    }

    private static void addCjkBigrams(StringBuilder cjk, Set<String> out) {
        int len = cjk.length();
        if (len < 2) return;
        for (int i = 0; i + 1 < len; i++) {
            out.add(cjk.substring(i, i + 2));
        }
    }

    private double computeKeywordScore(GalleryPicture pic, PictureAiProfile profile,
                                       RagSearchCriteria criteria, List<String> queryTokens,
                                       Integer keywordRank) {
        double score = 0.0;

        // 1. Explicit criteria tag matching
        if (criteria.tags() != null && !criteria.tags().isEmpty()
                && pic.tags() != null && !pic.tags().isEmpty()) {
            for (String searchTag : criteria.tags()) {
                String lower = searchTag.toLowerCase(Locale.ROOT);
                for (String picTag : pic.tags()) {
                    String picLower = picTag.toLowerCase(Locale.ROOT);
                    if (picLower.equals(lower)) {
                        score += 12.0;
                    } else if (picLower.contains(lower) || lower.contains(picLower)) {
                        score += 6.0;
                    }
                }
            }
        }

        // 2. Exact full query match in name/tags/profile
        String searchable = buildSearchableText(pic, profile);
        String lowerQuery = criteria.query() != null ? criteria.query().toLowerCase(Locale.ROOT).trim() : "";
        if (!lowerQuery.isEmpty()) {
            if (pic.name() != null && pic.name().toLowerCase(Locale.ROOT).contains(lowerQuery)) {
                score += 12.0;
            }
            if (profile != null && profile.subject() != null
                    && profile.subject().toLowerCase(Locale.ROOT).contains(lowerQuery)) {
                score += 10.0;
            }
        }

        // 3. Tokenized lexical overlap with BM25-style diminishing returns (crucial when criteria.tags is empty)
        if (!queryTokens.isEmpty() && !searchable.isBlank()) {
            int matchedTokens = 0;
            for (String token : queryTokens) {
                if (searchable.contains(token)) {
                    matchedTokens++;
                }
            }
            if (matchedTokens > 0) {
                double coverage = (double) matchedTokens / queryTokens.size();
                // BM25-like saturation on coverage
                score += 20.0 * ((coverage * 2.2) / (coverage + 1.2));
            }
        }

        // 4. Lexical recall rank bonus
        if (keywordRank != null) {
            score += 15.0 / (1.0 + 0.15 * (keywordRank - 1));
        }

        return score;
    }

    private double computeMetadataScore(GalleryPicture pic, PictureAiProfile profile,
                                        RagSearchCriteria criteria, List<String> queryTokens) {
        double score = 0.0;

        if (criteria.category() != null && criteria.category().equalsIgnoreCase(pic.category())) {
            score += 15.0;
        }

        if (profile == null) return score;

        if (criteria.styleHints() != null && profile.style() != null) {
            String profileStyle = profile.style().toLowerCase(Locale.ROOT);
            for (String hint : criteria.styleHints()) {
                if (profileStyle.contains(hint.toLowerCase(Locale.ROOT))) {
                    score += 10.0;
                }
            }
        }
        if (criteria.colorHints() != null && profile.colors() != null) {
            String profileColors = profile.colors().toLowerCase(Locale.ROOT);
            for (String hint : criteria.colorHints()) {
                if (profileColors.contains(hint.toLowerCase(Locale.ROOT))) {
                    score += 10.0;
                }
            }
        }
        if (criteria.compositionHints() != null && profile.composition() != null) {
            String profileComp = profile.composition().toLowerCase(Locale.ROOT);
            for (String hint : criteria.compositionHints()) {
                if (profileComp.contains(hint.toLowerCase(Locale.ROOT))) {
                    score += 10.0;
                }
            }
        }

        // Direct query-to-profile structured field alignment (subject / style / scene / mood)
        if (!queryTokens.isEmpty()) {
            score += fieldTokenOverlap(profile.subject(), queryTokens, 14.0);
            score += fieldTokenOverlap(profile.style(), queryTokens, 12.0);
            score += fieldTokenOverlap(profile.scene(), queryTokens, 8.0);
            score += fieldTokenOverlap(profile.mood(), queryTokens, 6.0);
        }

        return score;
    }

    private static double fieldTokenOverlap(String field, List<String> tokens, double maxPoints) {
        if (field == null || field.isBlank() || tokens.isEmpty()) return 0.0;
        String lower = field.toLowerCase(Locale.ROOT);
        int hits = 0;
        for (String t : tokens) {
            if (lower.contains(t)) hits++;
        }
        return hits == 0 ? 0.0 : maxPoints * ((double) hits / tokens.size());
    }
}
