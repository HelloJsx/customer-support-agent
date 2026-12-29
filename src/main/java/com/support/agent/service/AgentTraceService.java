package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.model.dto.chat.AgentStepView;
import com.support.agent.model.entity.AgentTrace;
import com.support.agent.model.enums.AgentType;
import com.support.agent.repository.AgentTraceRepository;
import com.support.agent.repository.TicketRepository;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AgentTraceService {

    private static final int SUMMARY_LIMIT = 1000;

    private final AgentTraceRepository agentTraceRepository;
    private final TicketRepository ticketRepository;

    @Transactional
    public AgentStepView record(UUID ticketId, String conversationId, int stepNo, AgentType agent,
                                String action, String inputSummary, String outputSummary,
                                String decision, long latencyMs) {
        return record(ticketId, conversationId, 1, stepNo, agent, action,
                inputSummary, outputSummary, decision, latencyMs);
    }

    @Transactional
    public AgentStepView record(UUID ticketId, String conversationId, int turnNo, int stepNo, AgentType agent,
                                String action, String inputSummary, String outputSummary,
                                String decision, long latencyMs) {
        AgentTrace trace = new AgentTrace();
        trace.setTicketId(ticketId);
        trace.setConversationId(conversationId);
        trace.setTurnNo(Math.max(1, turnNo));
        trace.setStepNo(stepNo);
        trace.setAgent(agent);
        trace.setAction(action);
        trace.setInputSummary(truncate(inputSummary));
        trace.setOutputSummary(truncate(outputSummary));
        trace.setDecision(decision);
        trace.setLatencyMs(latencyMs);
        agentTraceRepository.save(trace);
        return AgentStepView.from(trace);
    }

    /**
     * Allocates the next turn and step numbers while holding a row lock on the ticket, so
     * concurrent requests targeting the same ticket cannot read the same max value. Callers must
     * be inside a transaction; the lock is held until it commits (keep LLM calls outside).
     */
    @Transactional
    public TraceTurn allocateTurn(UUID ticketId) {
        ticketRepository.findByIdForUpdate(ticketId)
                .orElseThrow(() -> BusinessException.notFound("工单不存在: " + ticketId));
        int turnNo = agentTraceRepository.maxTurnNo(ticketId) + 1;
        int stepNo = agentTraceRepository.maxStepNo(ticketId) + 1;
        return new TraceTurn(turnNo, stepNo);
    }

    @Transactional(readOnly = true)
    public int nextStepNo(UUID ticketId) {
        return agentTraceRepository.maxStepNo(ticketId) + 1;
    }

    @Transactional(readOnly = true)
    public int nextTurnNo(UUID ticketId) {
        return agentTraceRepository.maxTurnNo(ticketId) + 1;
    }

    @Transactional
    public AgentStepView recordNext(UUID ticketId, String conversationId, AgentType agent,
                                    String action, String inputSummary, String outputSummary,
                                    String decision, long latencyMs) {
        TraceTurn turn = allocateTurn(ticketId);
        return record(ticketId, conversationId, turn.turnNo(), turn.startStepNo(),
                agent, action, inputSummary, outputSummary, decision, latencyMs);
    }

    @Transactional(readOnly = true)
    public List<AgentStepView> byTicket(UUID ticketId) {
        return agentTraceRepository.findByTicketIdOrderByTurnNoAscStepNoAsc(ticketId).stream()
                .map(AgentStepView::from)
                .toList();
    }

    private String truncate(String text) {
        if (text == null || text.length() <= SUMMARY_LIMIT) {
            return text;
        }
        return text.substring(0, SUMMARY_LIMIT);
    }

    public record TraceTurn(int turnNo, int startStepNo) {
    }
}
