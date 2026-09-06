CREATE TABLE ai.picture_ai_profile (
    picture_id bigint PRIMARY KEY,
    owner_user_id bigint NOT NULL,
    space_id bigint,
    visibility varchar(16) NOT NULL,
    review_status varchar(16) NOT NULL,
    source_version text NOT NULL,
    subject text,scene text,style text,colors text,composition text,lighting text,mood text,
    image_prompt text,index_text text,
    vector_status integer NOT NULL DEFAULT 0,
    analyzed_at timestamptz,create_time timestamptz NOT NULL DEFAULT now(),update_time timestamptz NOT NULL DEFAULT now()
);
-- Extension is installed by deployment administrator; the app never needs CREATE EXTENSION.
CREATE TABLE ai.picture_vector_store (
    id uuid PRIMARY KEY,
    content text,
    metadata json,
    embedding public.vector(1024)
);
CREATE INDEX picture_vector_embedding ON ai.picture_vector_store USING hnsw (embedding public.vector_cosine_ops);
