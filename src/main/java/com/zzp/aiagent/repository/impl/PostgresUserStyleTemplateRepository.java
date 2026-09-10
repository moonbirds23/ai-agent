package com.zzp.aiagent.repository.impl;

import com.zzp.aiagent.domain.template.UserStyleTemplate;
import com.zzp.aiagent.repository.UserStyleTemplateRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link UserStyleTemplateRepository} 的 PostgreSQL 实现（{@code ai.user_style_template}）。
 *
 * <p>每条语句都把 {@code owner_user_id} 与 {@code deleted_at IS NULL} 写进 WHERE：
 * 越权与已删除记录在 SQL 层就查不到，调用方无法通过响应差异区分「不存在」和「不属于你」。
 * 启用状态只在 {@link #findEnabledByOwnerAndId} 里过滤，列表接口必须能看到停用项。
 */
@Repository
@Profile("!test")
@Slf4j
public class PostgresUserStyleTemplateRepository implements UserStyleTemplateRepository {

    private static final String COLUMNS = """
            id, owner_user_id, name, prompt, negative_prompt, suggested_dimensions,
            enabled, created_at, updated_at, deleted_at
            """;

    private static final RowMapper<UserStyleTemplate> ROW_MAPPER = (rs, rowNum) -> new UserStyleTemplate(
            rs.getObject("id", UUID.class),
            rs.getLong("owner_user_id"),
            rs.getString("name"),
            rs.getString("prompt"),
            rs.getString("negative_prompt"),
            rs.getString("suggested_dimensions"),
            rs.getBoolean("enabled"),
            instant(rs, "created_at"),
            instant(rs, "updated_at"),
            instant(rs, "deleted_at"));

    private final NamedParameterJdbcTemplate jdbc;

    public PostgresUserStyleTemplateRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<UserStyleTemplate> findActiveByOwner(long ownerUserId) {
        return jdbc.query("""
                SELECT %s FROM ai.user_style_template
                WHERE owner_user_id = :owner AND deleted_at IS NULL
                ORDER BY updated_at DESC, id
                """.formatted(COLUMNS), owner(ownerUserId), ROW_MAPPER);
    }

    @Override
    public Optional<UserStyleTemplate> findActiveByOwnerAndId(long ownerUserId, UUID id) {
        return queryOne("""
                SELECT %s FROM ai.user_style_template
                WHERE owner_user_id = :owner AND id = :id AND deleted_at IS NULL
                """.formatted(COLUMNS), owner(ownerUserId).addValue("id", id));
    }

    @Override
    public Optional<UserStyleTemplate> findEnabledByOwnerAndId(long ownerUserId, UUID id) {
        return queryOne("""
                SELECT %s FROM ai.user_style_template
                WHERE owner_user_id = :owner AND id = :id
                  AND deleted_at IS NULL AND enabled = true
                """.formatted(COLUMNS), owner(ownerUserId).addValue("id", id));
    }

    @Override
    public Optional<UserStyleTemplate> findActiveByOwnerAndNameKey(long ownerUserId, String nameKey) {
        return queryOne("""
                SELECT %s FROM ai.user_style_template
                WHERE owner_user_id = :owner AND deleted_at IS NULL AND lower(name) = :nameKey
                """.formatted(COLUMNS), owner(ownerUserId).addValue("nameKey", nameKey));
    }

    @Override
    public long countActiveByOwner(long ownerUserId) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM ai.user_style_template
                WHERE owner_user_id = :owner AND deleted_at IS NULL
                """, owner(ownerUserId), Long.class);
        return count == null ? 0L : count;
    }

    @Override
    public UserStyleTemplate insert(UserStyleTemplate template) {
        return jdbc.queryForObject("""
                INSERT INTO ai.user_style_template
                    (id, owner_user_id, name, prompt, negative_prompt, suggested_dimensions, enabled)
                VALUES (:id, :owner, :name, :prompt, :negativePrompt, :dimensions, :enabled)
                RETURNING %s
                """.formatted(COLUMNS), new MapSqlParameterSource()
                .addValue("id", template.id())
                .addValue("owner", template.ownerUserId())
                .addValue("name", template.name())
                .addValue("prompt", template.prompt())
                .addValue("negativePrompt", template.negativePrompt())
                .addValue("dimensions", template.suggestedDimensions())
                .addValue("enabled", template.enabled()), ROW_MAPPER);
    }

    @Override
    public Optional<UserStyleTemplate> update(long ownerUserId, UUID id, String name, String prompt,
                                              String negativePrompt, String suggestedDimensions,
                                              boolean enabled) {
        return queryOne("""
                UPDATE ai.user_style_template
                SET name = :name, prompt = :prompt, negative_prompt = :negativePrompt,
                    suggested_dimensions = :dimensions, enabled = :enabled, updated_at = now()
                WHERE owner_user_id = :owner AND id = :id AND deleted_at IS NULL
                RETURNING %s
                """.formatted(COLUMNS), new MapSqlParameterSource()
                .addValue("owner", ownerUserId)
                .addValue("id", id)
                .addValue("name", name)
                .addValue("prompt", prompt)
                .addValue("negativePrompt", negativePrompt)
                .addValue("dimensions", suggestedDimensions)
                .addValue("enabled", enabled));
    }

    @Override
    public boolean softDelete(long ownerUserId, UUID id) {
        int updated = jdbc.update("""
                UPDATE ai.user_style_template
                SET deleted_at = now(), updated_at = now()
                WHERE owner_user_id = :owner AND id = :id AND deleted_at IS NULL
                """, owner(ownerUserId).addValue("id", id));
        return updated > 0;
    }

    private Optional<UserStyleTemplate> queryOne(String sql, MapSqlParameterSource params) {
        try {
            return Optional.ofNullable(jdbc.queryForObject(sql, params, ROW_MAPPER));
        } catch (EmptyResultDataAccessException notFound) {
            return Optional.empty();
        }
    }

    private static MapSqlParameterSource owner(long ownerUserId) {
        return new MapSqlParameterSource("owner", ownerUserId);
    }

    /** timestamptz -> Instant；列为 NULL 时返回 null（deleted_at 常态为 null）。 */
    private static java.time.Instant instant(java.sql.ResultSet rs, String column)
            throws java.sql.SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
