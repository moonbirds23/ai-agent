-- 邀请制 Alpha T3：个人风格模板（owner-scoped）。
-- 只保存用户自己的模板配置，不保存审核状态、版本历史、封面或分享字段。
-- 系统模板继续保存在 ai-agent YAML 中，不导入数据库。
-- 依赖：core 迁移先于 ai 迁移完成（见 docs/database-contract.md 第 2 节部署顺序）。
CREATE TABLE ai.user_style_template (
    id uuid PRIMARY KEY,
    owner_user_id bigint NOT NULL CHECK (owner_user_id > 0),
    name varchar(50) NOT NULL CHECK (length(btrim(name)) > 0),
    prompt varchar(2000) NOT NULL CHECK (length(btrim(prompt)) > 0),
    negative_prompt varchar(1000),
    suggested_dimensions varchar(32),
    enabled boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    deleted_at timestamptz,
    -- 账号状态与当前身份由 core 终审；这里只是引用完整性，不做跨 Schema 级联删除。
    CONSTRAINT user_style_template_owner_fk
        FOREIGN KEY (owner_user_id) REFERENCES core.app_user (id),
    -- 尺寸只允许应用真实支持的枚举，写入后不再解析比例别名。
    CONSTRAINT user_style_template_dimensions_allowed
        CHECK (suggested_dimensions IS NULL
               OR suggested_dimensions IN ('1024x1024', '1344x768', '768x1344'))
);

-- 同一用户同一软删状态下不允许出现仅大小写不同的重名模板；软删后名称可复用。
CREATE UNIQUE INDEX user_style_template_owner_name_active
    ON ai.user_style_template (owner_user_id, lower(name))
    WHERE deleted_at IS NULL;

-- 列表固定按 owner + 最近更新读取，索引与查询同形。
CREATE INDEX user_style_template_owner_updated
    ON ai.user_style_template (owner_user_id, updated_at DESC, id)
    WHERE deleted_at IS NULL;
