-- Stage 2: RabbitMQ consumer idempotency and out-of-order tracking table.
CREATE TABLE IF NOT EXISTS ai.mq_consumed_event (
    event_id UUID PRIMARY KEY,
    event_type VARCHAR(64) NOT NULL,
    aggregate_id BIGINT NOT NULL,
    source_version BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'CONSUMED',
    consumed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_mq_consumed_aggregate_version
    ON ai.mq_consumed_event (aggregate_id, source_version DESC);
