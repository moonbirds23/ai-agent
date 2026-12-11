package com.zzp.aiagent.manager;

import com.zzp.aiagent.domain.vector.VectorSearchHit;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@Profile("!test")
@Slf4j
public class PgVectorIndexService implements VectorIndexService {

    private final VectorStore vectorStore;
    private final com.zzp.aiagent.repository.GalleryPictureRepository pictures;

    public PgVectorIndexService(VectorStore vectorStore, com.zzp.aiagent.repository.GalleryPictureRepository pictures) {
        this.vectorStore = vectorStore;
        this.pictures = pictures;
    }

    private static final String METADATA_KEY_PICTURE_ID = "_pictureId";

    @Override
    public void upsertPictureVector(Long pictureId, String indexText, Map<String, Object> metadata) {
        var picture = requirePicture(pictureId);
        String docId = uuidForPicture(pictureId).toString();
        Map<String, Object> enriched = new java.util.LinkedHashMap<>(metadata != null ? metadata : Map.of());
        enriched.putAll(metadata(picture));
        enriched.put("pictureId",pictureId);
        enriched.put(METADATA_KEY_PICTURE_ID, pictureId);
        Document doc = Document.builder()
                .id(docId)
                .text(indexText)
                .metadata(enriched)
                .build();
        vectorStore.add(List.of(doc));
        log.debug("[PgVectorIndex] 索引写入 pictureId={} docId={}", pictureId, docId);
    }

    @Override
    public void deletePictureVector(Long pictureId) {
        requirePicture(pictureId);
        String docId = uuidForPicture(pictureId).toString();
        vectorStore.delete(docId);
        log.debug("[PgVectorIndex] 索引删除 pictureId={}", pictureId);
    }

    @Override
    public List<VectorSearchHit> search(String query, int topK, double minScore) {
        if (query == null || query.isBlank()) {
            return Collections.emptyList();
        }
        try {
            long owner = com.zzp.aiagent.security.UserExecutionContext.requireUserId();
            // launch-plan §5.2: the semantic recall set is the acting user's personal scope only.
            // Team spaces get a dedicated resource path later and the public gallery is served by
            // core directly, so neither is mixed into this default candidate set.
            String filter="ownerUserId == " + owner;
            List<Document> docs = vectorStore.similaritySearch(
                    org.springframework.ai.vectorstore.SearchRequest.builder()
                            .query(query)
                            .topK(topK)
                            .similarityThreshold(minScore)
                            .filterExpression(filter)
                            .build());
            var current=pictures.findByIds(docs.stream().map(this::extractPictureId).filter(java.util.Objects::nonNull).distinct().toList())
                    .stream().collect(java.util.stream.Collectors.toMap(com.zzp.aiagent.model.entity.GalleryPicture::id,p->p));
            return docs.stream()
                    .filter(doc -> {
                        var p = current.get(extractPictureId(doc));
                        Object metaVer = doc.getMetadata().get("resourceVersion");
                        return p != null && metaVer != null
                                && java.util.Objects.equals(String.valueOf(p.resourceVersion()), String.valueOf(metaVer));
                    })
                    .map(doc -> {
                        Long pictureId = extractPictureId(doc);
                        return new VectorSearchHit(pictureId, (double) doc.getScore(), metadata(current.get(pictureId)));
                    })
                    .filter(hit -> hit.pictureId() != null)
                    .toList();
        } catch (Exception e) {
            log.warn("[PgVectorIndex] 检索失败 queryLength={}", query != null ? query.length() : 0, e);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "向量检索服务暂时不可用");
        }
    }

    /**
     * 从 Document 中提取 pictureId，优先读取 metadata，回退解析 docId。
     */
    private com.zzp.aiagent.model.entity.GalleryPicture requirePicture(Long pictureId) {
        com.zzp.aiagent.security.UserExecutionContext.requireUserId();
        return pictures.findById(pictureId).orElseThrow(() -> new BusinessException(ErrorCode.GALLERY_OPERATION_FAILED, "图片不可访问"));
    }
    private Map<String,Object> metadata(com.zzp.aiagent.model.entity.GalleryPicture p){
        var values=new java.util.LinkedHashMap<String,Object>();
        if(p.id()!=null){values.put("pictureId",p.id());values.put("_pictureId",p.id());}values.put("ownerUserId",p.userId());
        values.put("spaceId",p.spaceId()==null?0L:p.spaceId());values.put("visibility",p.visibility());values.put("reviewStatus",p.reviewState());
        if(p.resourceVersion()!=null)values.put("resourceVersion",p.resourceVersion());
        values.values().removeIf(java.util.Objects::isNull);return values;
    }

    private Long extractPictureId(Document doc) {
        // 优先从 metadata 读取（uuid 格式的 docId 无法反解）
        if (doc.getMetadata() != null && doc.getMetadata().containsKey(METADATA_KEY_PICTURE_ID)) {
            Object val = doc.getMetadata().get(METADATA_KEY_PICTURE_ID);
            if (val instanceof Long l) return l;
            if (val instanceof Number n) return n.longValue();
            if (val instanceof String s) {
                try { return Long.parseLong(s); } catch (NumberFormatException ignored) {}
            }
        }
        // 回退：兼容旧格式 "pic-{id}"
        String docId = doc.getId();
        if (docId != null && docId.startsWith("pic-")) {
            try { return Long.parseLong(docId.substring(4)); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static Long toLong(Object val) {
        if (val instanceof Long l) return l;
        if (val instanceof Number n) return n.longValue();
        if (val instanceof String s) {
            try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    /**
     * 为 pictureId 生成确定性 UUID（PgVectorStore 要求 UUID 格式）。
     */
    static UUID uuidForPicture(Long pictureId) {
        return UUID.nameUUIDFromBytes(("picture:" + pictureId).getBytes(StandardCharsets.UTF_8));
    }
}
