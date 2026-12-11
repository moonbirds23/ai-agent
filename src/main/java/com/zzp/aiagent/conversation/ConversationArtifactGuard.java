package com.zzp.aiagent.conversation;

import com.zzp.aiagent.core.CorePictureClient;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.model.dto.memory.ChatMessageRecord;
import com.zzp.aiagent.model.dto.memory.ImageRef;
import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.model.vo.ChatResponseVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * G3.5：历史交付物读取时的 core 终审。
 *
 * <p>会话里持久化的 pictureId 只是“写入当时有权”，不构成永久读取凭证。图片被撤回、删除、
 * 转为他人私有或改归属之后，同一条历史消息不能再展示图片内容，也不能返回任何可据以构造
 * 内容 URL 的字段（否则前端会用 pictureId 拼 {@code /content} 并可能命中浏览器缓存）。
 *
 * <p>展示前把所有 pictureId 批量送 core batch-authorize（operation=REFERENCE）终审：
 * <ul>
 *   <li>仍授权 → 原样返回；</li>
 *   <li>撤权 / 删除 / 不可访问 → 替换为 {@code UNAVAILABLE} 占位，且不携带 name/url 等可辨识信息；</li>
 *   <li>core 不可用 / 响应无法确认 → fail-closed，同样按不可访问处理。</li>
 * </ul>
 *
 * <p>覆盖两条读取路径：历史消息 {@code GET .../messages} 与 turn 快照
 * {@code GET .../turns}、{@code GET .../turns/{turnId}}（T4 补全）。
 *
 * <p>该关口只作用于展示层，绝不写回 {@code core.picture} 的归属、审核或版本状态。
 */
@Component
@Profile("!test")
@RequiredArgsConstructor
@Slf4j
public class ConversationArtifactGuard {

    /** 展示占位类型：图片曾存在但当前不可访问。 */
    public static final String TYPE_UNAVAILABLE = "UNAVAILABLE";
    /** 结果/元数据里标记交付物可用性的键。 */
    public static final String ARTIFACT_STATUS = "artifactStatus";
    /** 不可访问时必须一并抹掉的字段：任何能直接定位图片内容的键。 */
    private static final Set<String> IDENTIFIABLE_KEYS = Set.of(
            "pictureId", "imageUrl", "imageBase64", "thumbnailUrl", "url");

    private final CorePictureClient core;

    /**
     * 对一批历史消息做展示前再授权。入参为 null/空时原样返回，不触发 core 调用。
     */
    public List<ChatMessageRecord> authorizeForDisplay(List<ChatMessageRecord> records) {
        if (records == null) return List.of();
        if (records.isEmpty()) return records;
        Set<Long> candidates = collectPictureIds(records);
        if (candidates.isEmpty()) return records;
        Set<Long> granted = authorize(candidates);
        return records.stream().map(record -> sanitize(record, granted)).toList();
    }

    /**
     * 对一批 turn（{@code GET /api/v1/ai/conversations/{id}/turns}）做展示前再授权。
     *
     * <p>turn 的 {@code result} 里保存的 pictureId 与历史消息同源，同样只是「写入当时有权」；
     * 这里批量一次 core 终审，撤权/删除/不可访问的 result 降级为 {@link #TYPE_UNAVAILABLE} 占位
     * （type=UNAVAILABLE，且不返回 pictureId/imageUrl/imageBase64），绝不退回浏览器缓存。
     */
    public List<ConversationStore.TurnView> authorizeTurnsForDisplay(List<ConversationStore.TurnView> turns) {
        if (turns == null) return List.of();
        if (turns.isEmpty()) return turns;
        Set<Long> candidates = new LinkedHashSet<>();
        for (ConversationStore.TurnView turn : turns) {
            if (turn != null) addPictureId(turn.result(), candidates);
        }
        if (candidates.isEmpty()) return turns;
        Set<Long> granted = authorize(candidates);
        return turns.stream().map(turn -> sanitize(turn, granted)).toList();
    }

    /** 单个 turn（{@code GET .../turns/{turnId}}）的同语义终审；不存在时原样返回 {@code null}。 */
    public ConversationStore.TurnView authorizeTurnForDisplay(ConversationStore.TurnView turn) {
        if (turn == null) return null;
        return authorizeTurnsForDisplay(List.of(turn)).getFirst();
    }

    private Set<Long> authorize(Set<Long> ids) {
        if (ids.isEmpty()) return Set.of();
        try {
            Set<Long> granted = new HashSet<>();
            for (GalleryPicture picture : core.authorize(List.copyOf(ids))) {
                if (picture != null && picture.id() != null) granted.add(picture.id());
            }
            return granted;
        } catch (BusinessException uncertain) {
            // fail-closed：无法确认授权时一律按不可访问处理，绝不回退到历史 URL 或浏览器缓存。
            log.warn("[ConversationArtifactGuard] core 授权不可用，历史图片统一降级为 {}: {}",
                    TYPE_UNAVAILABLE, uncertain.getMessage());
            return Set.of();
        }
    }

    private Set<Long> collectPictureIds(List<ChatMessageRecord> records) {
        Set<Long> ids = new LinkedHashSet<>();
        for (ChatMessageRecord record : records) {
            if (record.imageRefs() != null) {
                for (ImageRef ref : record.imageRefs()) {
                    if (ref != null && ref.pictureId() != null && !TYPE_UNAVAILABLE.equals(ref.type())) {
                        ids.add(ref.pictureId());
                    }
                }
            }
            addPictureId(record.result(), ids);
            addPictureId(record.metadata(), ids);
        }
        return ids;
    }

    private void addPictureId(Map<String, Object> values, Set<Long> ids) {
        if (values == null) return;
        Object value = values.get("pictureId");
        if (value instanceof Number number) {
            ids.add(number.longValue());
        } else if (value instanceof String text) {
            try {
                ids.add(Long.parseLong(text.trim()));
            } catch (NumberFormatException notAnId) {
                log.debug("[ConversationArtifactGuard] 忽略非数字 pictureId 元数据");
            }
        }
    }

    private void addPictureId(ChatResponseVO result, Set<Long> ids) {
        if (result != null && result.pictureId() != null) {
            ids.add(result.pictureId());
        }
    }

    /** turn 的 result 只暴露永久 pictureId；撤权后整段 result 降级为 UNAVAILABLE 占位。 */
    private ConversationStore.TurnView sanitize(ConversationStore.TurnView turn, Set<Long> granted) {
        ChatResponseVO result = turn.result();
        if (result == null || result.pictureId() == null || granted.contains(result.pictureId())) {
            return turn;
        }
        return new ConversationStore.TurnView(turn.turnId(), turn.conversationId(), turn.requestKey(), turn.sequence(),
                turn.status(),
                new ChatResponseVO(result.chatId(), TYPE_UNAVAILABLE, result.message(),
                        null, null, result.turnId(), null, false),
                turn.createdAt(), turn.updatedAt());
    }

    private ChatMessageRecord sanitize(ChatMessageRecord record, Set<Long> granted) {
        List<ImageRef> refs = record.imageRefs() == null
                ? null
                : record.imageRefs().stream().map(ref -> revoke(ref, granted)).toList();
        return new ChatMessageRecord(record.id(), record.conversationId(), record.role(), record.content(),
                refs, revoke(record.metadata(), granted), record.createdAt(), record.turnId(),
                revoke(record.result(), granted));
    }

    /** 保留引用槽位（pictureId 是前端定位该占位符所需的最小标识），去掉其它一切可辨识字段。 */
    private ImageRef revoke(ImageRef ref, Set<Long> granted) {
        if (ref == null || ref.pictureId() == null || TYPE_UNAVAILABLE.equals(ref.type())) return ref;
        if (granted.contains(ref.pictureId())) return ref;
        return new ImageRef(TYPE_UNAVAILABLE, ref.pictureId(), null);
    }

    private Map<String, Object> revoke(Map<String, Object> values, Set<Long> granted) {
        if (values == null || values.isEmpty()) return values;
        Object raw = values.get("pictureId");
        Long pictureId = raw instanceof Number number ? number.longValue() : null;
        if (pictureId == null || granted.contains(pictureId)) return values;
        Map<String, Object> sanitized = new LinkedHashMap<>();
        values.forEach((key, value) -> {
            if (!IDENTIFIABLE_KEYS.contains(key)) sanitized.put(key, value);
        });
        sanitized.put(ARTIFACT_STATUS, TYPE_UNAVAILABLE);
        return sanitized;
    }
}
