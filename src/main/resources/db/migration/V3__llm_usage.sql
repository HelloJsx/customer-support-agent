CREATE TABLE llm_usage (
    id UUID NOT NULL,
    ticket_id UUID,
    conversation_id VARCHAR(64),
    agent VARCHAR(32) NOT NULL,
    model VARCHAR(128),
    input_tokens INTEGER NOT NULL,
    output_tokens INTEGER NOT NULL,
    total_tokens INTEGER NOT NULL,
    estimated_cost NUMERIC(14, 6) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_llm_usage PRIMARY KEY (id)
);

CREATE INDEX idx_llm_usage_ticket_id ON llm_usage (ticket_id);
CREATE INDEX idx_llm_usage_conversation_id ON llm_usage (conversation_id);
CREATE INDEX idx_llm_usage_created_at ON llm_usage (created_at);
