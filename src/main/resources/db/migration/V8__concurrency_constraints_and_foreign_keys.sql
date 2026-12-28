ALTER TABLE conversations ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE tickets ADD COLUMN active_key VARCHAR(200);
UPDATE tickets SET active_key = CASE
    WHEN intent = 'REFUND' AND status IN ('PENDING', 'IN_PROGRESS', 'WAITING_APPROVAL')
        THEN conversation_id || '|' || customer_no || '|REFUND'
    WHEN intent = 'ESCALATION' AND status IN ('PENDING', 'IN_PROGRESS', 'ESCALATED')
        THEN conversation_id || '|' || customer_no || '|ESCALATION'
    WHEN intent IN ('KNOWLEDGE', 'ORDER', 'UNKNOWN') AND status IN ('PENDING', 'IN_PROGRESS')
        THEN conversation_id || '|' || customer_no || '|READONLY'
    ELSE NULL
END;
CREATE UNIQUE INDEX uk_tickets_active_scope ON tickets (active_key);
CREATE INDEX idx_tickets_active_lookup ON tickets (conversation_id, customer_no, status);

ALTER TABLE refund_requests ADD COLUMN open_order_key VARCHAR(64);
UPDATE refund_requests SET open_order_key = order_no
    WHERE status IN ('PENDING_APPROVAL', 'APPROVED', 'EXECUTING');
CREATE UNIQUE INDEX uk_refund_requests_open_order ON refund_requests (open_order_key);
CREATE INDEX idx_refund_requests_order_status ON refund_requests (order_no, status);

CREATE INDEX idx_ticket_messages_conversation_created ON ticket_messages (conversation_id, created_at);
CREATE INDEX idx_approval_requests_conversation_id ON approval_requests (conversation_id);

ALTER TABLE ticket_messages
    ADD CONSTRAINT fk_ticket_messages_ticket FOREIGN KEY (ticket_id) REFERENCES tickets (id);
ALTER TABLE agent_traces
    ADD CONSTRAINT fk_agent_traces_ticket FOREIGN KEY (ticket_id) REFERENCES tickets (id);
ALTER TABLE approval_requests
    ADD CONSTRAINT fk_approval_requests_ticket FOREIGN KEY (ticket_id) REFERENCES tickets (id);
ALTER TABLE refund_requests
    ADD CONSTRAINT fk_refund_requests_ticket FOREIGN KEY (ticket_id) REFERENCES tickets (id);
ALTER TABLE refund_requests
    ADD CONSTRAINT fk_refund_requests_approval FOREIGN KEY (approval_id) REFERENCES approval_requests (id);
