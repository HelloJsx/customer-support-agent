ALTER TABLE conversations ADD COLUMN turn_seq BIGINT NOT NULL DEFAULT 0;

CREATE TABLE chat_idempotency (
    id UUID NOT NULL,
    customer_no VARCHAR(64) NOT NULL,
    client_message_id VARCHAR(128) NOT NULL,
    conversation_id VARCHAR(64),
    message_hash VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    response_json TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_chat_idempotency PRIMARY KEY (id),
    CONSTRAINT uk_chat_idempotency_customer_message UNIQUE (customer_no, client_message_id)
);

CREATE INDEX idx_chat_idempotency_status_updated ON chat_idempotency (status, updated_at);
