ALTER TABLE llm_usage ADD COLUMN prompt_version VARCHAR(64);
ALTER TABLE llm_usage ADD COLUMN latency_ms BIGINT NOT NULL DEFAULT 0;

CREATE INDEX idx_llm_usage_prompt_version ON llm_usage (prompt_version);
