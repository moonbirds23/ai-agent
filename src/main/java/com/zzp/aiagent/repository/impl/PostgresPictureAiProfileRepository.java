package com.zzp.aiagent.repository.impl;

import com.zzp.aiagent.model.entity.PictureAiProfile;
import com.zzp.aiagent.repository.PictureAiProfileRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

@Repository
@Profile("!test")
@Slf4j
public class PostgresPictureAiProfileRepository implements PictureAiProfileRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final com.zzp.aiagent.core.CorePictureClient core;

    public PostgresPictureAiProfileRepository(NamedParameterJdbcTemplate jdbc,com.zzp.aiagent.core.CorePictureClient core) {
        this.jdbc = jdbc;
        this.core = core;
    }

    private static final RowMapper<PictureAiProfile> ROW_MAPPER = (rs, rowNum) -> {
        Timestamp analyzedAt = rs.getTimestamp("analyzed_at");
        return new PictureAiProfile(
                rs.getLong("picture_id"),
                rs.getString("subject"),
                rs.getString("scene"),
                rs.getString("style"),
                rs.getString("colors"),
                rs.getString("composition"),
                rs.getString("lighting"),
                rs.getString("mood"),
                rs.getString("image_prompt"),
                rs.getString("index_text"),
                rs.getInt("vector_status"),
                analyzedAt != null ? analyzedAt.toLocalDateTime() : null
        );
    };

    @Override
    public PictureAiProfile save(PictureAiProfile profile) {
        var picture=core.get(profile.pictureId());

        String sql = """
                INSERT INTO ai.picture_ai_profile (picture_id, subject, scene, style, colors,
                    composition, lighting, mood, image_prompt, index_text, vector_status, analyzed_at,
                    owner_user_id,space_id,visibility,review_status,source_version)
                VALUES (:pictureId, :subject, :scene, :style, :colors,
                    :composition, :lighting, :mood, :imagePrompt, :indexText, :vectorStatus, :analyzedAt,
                    :owner,:space,:visibility,:review,:version)
                ON CONFLICT (picture_id) DO UPDATE SET
                    subject = EXCLUDED.subject, scene = EXCLUDED.scene, style = EXCLUDED.style,
                    colors = EXCLUDED.colors, composition = EXCLUDED.composition, lighting = EXCLUDED.lighting,
                    mood = EXCLUDED.mood, image_prompt = EXCLUDED.image_prompt,
                    index_text = EXCLUDED.index_text, vector_status = EXCLUDED.vector_status,
                    analyzed_at = EXCLUDED.analyzed_at, update_time = now(),
                    owner_user_id=EXCLUDED.owner_user_id,space_id=EXCLUDED.space_id,visibility=EXCLUDED.visibility,
                    review_status=EXCLUDED.review_status,source_version=EXCLUDED.source_version
                """;
        MapSqlParameterSource params = profileParams(profile).addValue("owner",picture.userId()).addValue("space",picture.spaceId())
                .addValue("visibility",picture.visibility()).addValue("review",picture.reviewState()).addValue("version",picture.resourceVersion());
        jdbc.update(sql, params);
        log.debug("[PostgresProfileRepo] 保存画像 pictureId={}", profile.pictureId());
        return findByPictureId(profile.pictureId())
                .orElseThrow(() -> new RuntimeException("保存后读取失败 pictureId=" + profile.pictureId()));
    }

    @Override
    public Optional<PictureAiProfile> findByPictureId(Long pictureId) {
        var allowed=core.authorize(List.of(pictureId));
        if(allowed.isEmpty())return Optional.empty();
        try {
            return Optional.ofNullable(jdbc.queryForObject(
                    "SELECT * FROM ai.picture_ai_profile WHERE picture_id=:pictureId AND source_version=:version",
                    actorParams().addValue("pictureId", pictureId).addValue("version",allowed.getFirst().resourceVersion()), ROW_MAPPER));
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    @Override
    public List<PictureAiProfile> findByPictureIds(List<Long> pictureIds) {
        if (pictureIds == null || pictureIds.isEmpty()) return Collections.emptyList();
        var allowed=core.authorize(pictureIds);
        if(allowed.isEmpty())return List.of();
        var versions=allowed.stream().collect(java.util.stream.Collectors.toMap(com.zzp.aiagent.model.entity.GalleryPicture::id,p->p.resourceVersion()));
        var ids=allowed.stream().map(com.zzp.aiagent.model.entity.GalleryPicture::id).toList();
        // Join each fresh version in SQL so stale derived content never reaches callers.
        var results=new java.util.ArrayList<PictureAiProfile>();
        for(Long id:ids)results.addAll(jdbc.query("SELECT * FROM ai.picture_ai_profile WHERE picture_id=:id AND source_version=:version",
                new MapSqlParameterSource("id",id).addValue("version",versions.get(id)),ROW_MAPPER));
        return results;
    }

    @Override
    public void deleteByPictureId(Long pictureId) {
        core.get(pictureId);
        jdbc.update("DELETE FROM ai.picture_ai_profile WHERE picture_id=:pictureId",
                actorParams().addValue("pictureId", pictureId));
        log.debug("[PostgresProfileRepo] 删除画像 pictureId={}", pictureId);
    }

    private MapSqlParameterSource actorParams() {
        return new MapSqlParameterSource("actorId", com.zzp.aiagent.security.UserExecutionContext.requireUserId());
    }

    private MapSqlParameterSource profileParams(PictureAiProfile p) {
        return new MapSqlParameterSource()
                .addValue("pictureId", p.pictureId())
                .addValue("subject", p.subject())
                .addValue("scene", p.scene())
                .addValue("style", p.style())
                .addValue("colors", p.colors())
                .addValue("composition", p.composition())
                .addValue("lighting", p.lighting())
                .addValue("mood", p.mood())
                .addValue("imagePrompt", p.imagePrompt())
                .addValue("indexText", p.indexText())
                .addValue("vectorStatus", p.vectorStatus())
                .addValue("analyzedAt", p.analyzedAt() != null ? Timestamp.valueOf(p.analyzedAt()) : null);
    }
}
