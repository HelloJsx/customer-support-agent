ALTER TABLE outbox_events ADD COLUMN claim_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE outbox_events ADD COLUMN lease_owner VARCHAR(128);
ALTER TABLE outbox_events ADD COLUMN lease_expires_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE outbox_events ADD COLUMN gateway_attempted_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE outbox_events ADD COLUMN confirmation_attempts INTEGER NOT NULL DEFAULT 0;

CREATE INDEX idx_outbox_events_lease ON outbox_events (status, lease_expires_at);
CREATE INDEX idx_outbox_events_confirm ON outbox_events (status, next_retry_at);
