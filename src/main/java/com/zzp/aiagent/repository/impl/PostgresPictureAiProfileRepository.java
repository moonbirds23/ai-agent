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

    public PostgresPictureAiProfileRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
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
        var ownerParams = actorParams().addValue("pictureId", profile.pictureId());
        Integer owned = jdbc.queryForObject("SELECT COUNT(*) FROM gallery_picture WHERE id=:pictureId AND user_id=:actorId AND is_delete=0", ownerParams, Integer.class);
        if (owned == null || owned != 1) throw new com.zzp.aiagent.exception.BusinessException(com.zzp.aiagent.exception.ErrorCode.RESOURCE_NOT_FOUND, "图片不可访问");

        String sql = """
                INSERT INTO picture_ai_profile (picture_id, subject, scene, style, colors,
                    composition, lighting, mood, image_prompt, index_text, vector_status, analyzed_at)
                VALUES (:pictureId, :subject, :scene, :style, :colors,
                    :composition, :lighting, :mood, :imagePrompt, :indexText, :vectorStatus, :analyzedAt)
                ON CONFLICT (picture_id) DO UPDATE SET
                    subject = EXCLUDED.subject, scene = EXCLUDED.scene, style = EXCLUDED.style,
                    colors = EXCLUDED.colors, composition = EXCLUDED.composition, lighting = EXCLUDED.lighting,
                    mood = EXCLUDED.mood, image_prompt = EXCLUDED.image_prompt,
                    index_text = EXCLUDED.index_text, vector_status = EXCLUDED.vector_status,
                    analyzed_at = EXCLUDED.analyzed_at, update_time = now()
                """;
        MapSqlParameterSource params = profileParams(profile);
        jdbc.update(sql, params);
        log.debug("[PostgresProfileRepo] 保存画像 pictureId={}", profile.pictureId());
        return findByPictureId(profile.pictureId())
                .orElseThrow(() -> new RuntimeException("保存后读取失败 pictureId=" + profile.pictureId()));
    }

    @Override
    public Optional<PictureAiProfile> findByPictureId(Long pictureId) {
        try {
            return Optional.ofNullable(jdbc.queryForObject(
                    "SELECT * FROM picture_ai_profile WHERE picture_id=:pictureId AND EXISTS(SELECT 1 FROM gallery_picture gp WHERE gp.id=picture_ai_profile.picture_id AND gp.user_id=:actorId AND gp.is_delete=0)",
                    actorParams().addValue("pictureId", pictureId), ROW_MAPPER));
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    @Override
    public List<PictureAiProfile> findByPictureIds(List<Long> pictureIds) {
        if (pictureIds == null || pictureIds.isEmpty()) return Collections.emptyList();
        return jdbc.query(
                "SELECT * FROM picture_ai_profile WHERE picture_id IN (:pictureIds) AND EXISTS(SELECT 1 FROM gallery_picture gp WHERE gp.id=picture_ai_profile.picture_id AND gp.user_id=:actorId AND gp.is_delete=0)",
                actorParams().addValue("pictureIds", pictureIds), ROW_MAPPER);
    }

    @Override
    public void deleteByPictureId(Long pictureId) {
        jdbc.update("DELETE FROM picture_ai_profile WHERE picture_id=:pictureId AND EXISTS(SELECT 1 FROM gallery_picture gp WHERE gp.id=picture_ai_profile.picture_id AND gp.user_id=:actorId AND gp.is_delete=0)",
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
