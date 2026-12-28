package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.model.dto.chat.AgentStepView;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.AgentType;
import com.support.agent.repository.AgentTraceRepository;
import com.support.agent.service.AgentTraceService;
import com.support.agent.service.TicketService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class TraceGovernanceIntegrationTest {

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private TicketService ticketService;
    @Autowired
    private AgentTraceService traceService;
    @Autowired
    private AgentTraceRepository traceRepository;

    @Test
    void multiTurnTracesIncrementTurnAndKeepUniqueOrderedStepNumbers() {
        String conversationId = "test-p05-trace-" + UUID.randomUUID();

        ChatResponse first = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"));
        ChatResponse second = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"));
        assertThat(second.ticketNo()).isEqualTo(first.ticketNo());

        List<AgentStepView> traces = ticketService.detail(first.ticketNo()).traces();
        assertThat(traces).isNotEmpty();
        assertThat(traces).extracting(AgentStepView::turnNo).contains(1, 2);
        for (int i = 0; i < traces.size(); i++) {
            AgentStepView step = traces.get(i);
            assertThat(step.createdAt()).isNotNull();
            assertThat(step.inputSummary()).isNotNull();
            assertThat(step.outputSummary()).isNotNull();
            if (i > 0) {
                AgentStepView previous = traces.get(i - 1);
                assertThat(step.stepNo()).isGreaterThan(previous.stepNo());
                assertThat(step.turnNo()).isGreaterThanOrEqualTo(previous.turnNo());
                if (step.turnNo() == previous.turnNo()) {
                    assertThat(step.stepNo()).isGreaterThan(previous.stepNo());
                }
            }
        }
        int lastFirstTurnStep = traces.stream()
                .filter(step -> step.turnNo() == 1)
                .mapToInt(AgentStepView::stepNo)
                .max()
                .orElseThrow();
        int firstSecondTurnStep = traces.stream()
                .filter(step -> step.turnNo() == 2)
                .mapToInt(AgentStepView::stepNo)
                .min()
                .orElseThrow();
        assertThat(firstSecondTurnStep).isGreaterThan(lastFirstTurnStep);
        assertThat(traceService.byTicket(ticketService.getByTicketNo(first.ticketNo()).getId()))
                .hasSameSizeAs(traces);
    }

    @Test
    void traceSummariesAreTruncatedAndNextStepNoUsesMaxAggregation() {
        String conversationId = "test-p05-truncate-" + UUID.randomUUID();
        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"));
        Ticket ticket = ticketService.getByTicketNo(response.ticketNo());
        String huge = "x".repeat(2000);

        AgentStepView recorded = traceService.recordNext(
                ticket.getId(), conversationId, AgentType.HUMAN,
                "manual_note", huge, huge, "noted", 5);

        assertThat(recorded.inputSummary()).hasSize(1000);
        assertThat(recorded.outputSummary()).hasSize(1000);
        assertThat(traceService.nextStepNo(ticket.getId()))
                .isEqualTo(traceRepository.maxStepNo(ticket.getId()) + 1);
        assertThat(traceService.byTicket(ticket.getId()))
                .anyMatch(step -> "manual_note".equals(step.action())
                        && step.inputSummary().length() == 1000
                        && step.outputSummary().length() == 1000);
    }
}
