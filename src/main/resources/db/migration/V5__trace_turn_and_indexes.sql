ALTER TABLE agent_traces ADD COLUMN turn_no INTEGER NOT NULL DEFAULT 1;

CREATE INDEX idx_agent_traces_ticket_turn_step ON agent_traces (ticket_id, turn_no, step_no);
CREATE INDEX idx_agent_traces_conversation_turn_step ON agent_traces (conversation_id, turn_no, step_no);
