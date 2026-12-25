ALTER TABLE refund_requests ADD COLUMN executed_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE refund_requests ADD COLUMN failure_reason TEXT;
ALTER TABLE refund_requests ADD COLUMN external_refund_no VARCHAR(128);
ALTER TABLE refund_requests ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

CREATE TABLE outbox_events (
    id UUID NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    aggregate_key VARCHAR(128) NOT NULL,
    payload TEXT,
    status VARCHAR(32) NOT NULL,
    retry_count INTEGER NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMP WITH TIME ZONE,
    last_error TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_outbox_events PRIMARY KEY (id),
    CONSTRAINT uk_outbox_events_type_aggregate UNIQUE (event_type, aggregate_key)
);

CREATE INDEX idx_outbox_events_status_retry ON outbox_events (status, next_retry_at);
