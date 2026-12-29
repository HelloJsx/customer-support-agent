-- Unique trace position per ticket. Application code allocates turn/step numbers under a ticket
-- row lock; this unique index is the final database guard against duplicate numbering.
CREATE UNIQUE INDEX uk_agent_traces_ticket_step ON agent_traces (ticket_id, step_no);
