package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.model.dto.approval.ApprovalDecisionRequest;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.MessageView;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.entity.OutboxEvent;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.ApprovalStatus;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.MessageRole;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.OutboxStatus;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.OutboxEventRepository;
import com.support.agent.repository.RefundRequestRepository;
import com.support.agent.service.ApprovalService;
import com.support.agent.service.OutboxService;
import com.support.agent.service.RefundOutboxProcessor;
import com.support.agent.service.TicketService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class RefundApprovalFlowTest {

    @Autowired
    private AgentOrchestrator orchestrator;

    @Autowired
    private ApprovalService approvalService;

    @Autowired
    private RefundRequestRepository refundRepository;

    @Autowired
    private CustomerOrderRepository orderRepository;

    @Autowired
    private OutboxEventRepository outboxRepository;

    @Autowired
    private RefundOutboxProcessor refundOutboxProcessor;

    @Autowired
    private TicketService ticketService;

    @Test
    void refundRequiresHumanApprovalBeforeExecution() {
        outboxRepository.deleteAll();
        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001",
                "test-refund-" + UUID.randomUUID(),
                "我要退款，订单 ORD-2026003"));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isTrue();
        assertThat(response.approvalNo()).isNotBlank();
        assertThat(response.refundNo()).isNotBlank();
        assertThat(response.toolsUsed()).anyMatch(tool -> tool.startsWith("draftRefund"));

        RefundRequest refund = refundRepository.findByRefundNo(response.refundNo()).orElseThrow();
        assertThat(refund.getStatus()).isEqualTo(RefundStatus.PENDING_APPROVAL);
        assertThat(approvalService.get(response.approvalNo()).status()).isEqualTo(ApprovalStatus.PENDING);

        var decided = approvalService.decide(response.approvalNo(),
                new ApprovalDecisionRequest(true, "test-admin", "符合退款条件"));
        assertThat(decided.status()).isEqualTo(ApprovalStatus.APPROVED);

        // Approval only queues execution; it must not claim the refund has already executed.
        RefundRequest approvedRefund = refundRepository.findByRefundNo(response.refundNo()).orElseThrow();
        assertThat(approvedRefund.getStatus()).isEqualTo(RefundStatus.APPROVED);
        assertThat(approvedRefund.getExecutedAt()).isNull();

        CustomerOrder order = orderRepository.findByOrderNo("ORD-2026003").orElseThrow();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.REFUNDING);

        Ticket ticket = ticketService.getByTicketNo(response.ticketNo());
        assertThat(ticket.getStatus()).isEqualTo(TicketStatus.IN_PROGRESS);
        assertThat(ticket.getResolution()).contains("退款处理中");

        OutboxEvent event = outboxRepository
                .findByEventTypeAndAggregateKey(OutboxService.REFUND_EXECUTION_REQUESTED, response.refundNo())
                .orElseThrow();
        assertThat(event.getStatus()).isEqualTo(OutboxStatus.NEW);
        assertThat(event.getRetryCount()).isZero();

        assertThat(ticketService.messages(response.conversationId()))
                .filteredOn(message -> message.role() == MessageRole.SYSTEM)
                .extracting(MessageView::content)
                .noneMatch(content -> content.contains("操作已执行"))
                .anyMatch(content -> content.contains("执行队列") && content.contains("1-3 个工作日"));

        // Outbox processing drives the refund to its terminal state. Another cached test context
        // may share the in-memory H2 database and process the event first, so 0 or 1 is valid.
        assertThat(refundOutboxProcessor.processDueEvents()).isBetween(0, 1);

        RefundRequest executedRefund = refundRepository.findByRefundNo(response.refundNo()).orElseThrow();
        assertThat(executedRefund.getStatus()).isEqualTo(RefundStatus.EXECUTED);
        assertThat(executedRefund.getExecutedAt()).isNotNull();
        assertThat(executedRefund.getExternalRefundNo()).isNotBlank();
        assertThat(executedRefund.getFailureReason()).isNull();

        CustomerOrder refundedOrder = orderRepository.findByOrderNo("ORD-2026003").orElseThrow();
        assertThat(refundedOrder.getStatus()).isEqualTo(OrderStatus.REFUNDED);

        Ticket resolvedTicket = ticketService.getByTicketNo(response.ticketNo());
        assertThat(resolvedTicket.getStatus()).isEqualTo(TicketStatus.RESOLVED);
        assertThat(resolvedTicket.getResolution()).contains("退款已执行");

        OutboxEvent sentEvent = outboxRepository
                .findByEventTypeAndAggregateKey(OutboxService.REFUND_EXECUTION_REQUESTED, response.refundNo())
                .orElseThrow();
        assertThat(sentEvent.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(sentEvent.getNextRetryAt()).isNull();

        assertThat(ticketService.messages(response.conversationId()))
                .filteredOn(message -> message.role() == MessageRole.SYSTEM)
                .extracting(MessageView::content)
                .anyMatch(content -> content.contains("退款已执行") && content.contains(response.refundNo()));

        // Re-running the processor is a no-op: already sent events are not picked up again.
        assertThat(refundOutboxProcessor.processDueEvents()).isZero();
    }
}
