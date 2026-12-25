package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.model.dto.approval.ApprovalDecisionRequest;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.MessageView;
import com.support.agent.model.dto.ticket.UpdateTicketStatusRequest;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.ApprovalStatus;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.MessageRole;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.repository.ApprovalRequestRepository;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.OutboxEventRepository;
import com.support.agent.repository.RefundRequestRepository;
import com.support.agent.service.ApprovalService;
import com.support.agent.service.OutboxService;
import com.support.agent.service.RefundService;
import com.support.agent.service.TicketService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class TicketStateIsolationTest {

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private ApprovalService approvalService;
    @Autowired
    private RefundService refundService;
    @Autowired
    private TicketService ticketService;
    @Autowired
    private RefundRequestRepository refundRepository;
    @Autowired
    private ApprovalRequestRepository approvalRepository;
    @Autowired
    private CustomerOrderRepository orderRepository;
    @Autowired
    private OutboxEventRepository outboxRepository;

    @Test
    void escalationThenRefundUsesIndependentTicketWithoutOrphanDrafts() {
        String orderNo = createDeliveredOrder();
        String conversationId = "test-p02-isolation-" + UUID.randomUUID();

        ChatResponse escalation = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我要投诉你们的服务"));
        assertThat(escalation.intent()).isEqualTo(Intent.ESCALATION);
        Ticket escalationTicket = ticketService.getByTicketNo(escalation.ticketNo());
        assertThat(escalationTicket.getStatus()).isEqualTo(TicketStatus.ESCALATED);

        ChatResponse refund = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我要退款，订单 " + orderNo));
        assertThat(refund.intent()).isEqualTo(Intent.REFUND);
        assertThat(refund.requiresApproval()).isTrue();
        assertThat(refund.approvalNo()).isNotBlank();
        assertThat(refund.refundNo()).isNotBlank();
        assertThat(refund.ticketNo()).isNotEqualTo(escalation.ticketNo());

        Ticket refundTicket = ticketService.getByTicketNo(refund.ticketNo());
        assertThat(refundTicket.getStatus()).isEqualTo(TicketStatus.WAITING_APPROVAL);
        assertThat(refundTicket.getIntent()).isEqualTo(Intent.REFUND);
        assertThat(ticketService.getByTicketNo(escalation.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.ESCALATED);

        RefundRequest refundRequest = refundRepository.findByRefundNo(refund.refundNo()).orElseThrow();
        assertThat(refundRequest.getStatus()).isEqualTo(RefundStatus.PENDING_APPROVAL);
        assertThat(refundRequest.getTicketId()).isEqualTo(refundTicket.getId());
        assertThat(approvalService.get(refund.approvalNo()).ticketId()).isEqualTo(refundTicket.getId());
        assertThat(refundRepository.findAll())
                .noneMatch(row -> escalationTicket.getId().equals(row.getTicketId()));
        assertThat(approvalRepository.findByTicketIdOrderByCreatedAtDesc(escalationTicket.getId()))
                .isEmpty();
    }

    @Test
    void createDraftOnEscalatedTicketFailsFastWithoutLeavingOrphanRows() {
        String orderNo = createDeliveredOrder();
        String conversationId = "test-p02-direct-" + UUID.randomUUID();
        ChatResponse escalation = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我要投诉你们的服务"));
        Ticket escalationTicket = ticketService.getByTicketNo(escalation.ticketNo());
        assertThat(escalationTicket.getStatus()).isEqualTo(TicketStatus.ESCALATED);

        assertThatThrownBy(() -> refundService.createDraft(
                orderNo, "CUST-001", "direct test", escalationTicket.getId(), conversationId))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不允许");

        assertThat(ticketService.getByTicketNo(escalation.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.ESCALATED);
        assertThat(refundRepository.findAll())
                .noneMatch(row -> escalationTicket.getId().equals(row.getTicketId()));
        assertThat(approvalRepository.findByTicketIdOrderByCreatedAtDesc(escalationTicket.getId()))
                .isEmpty();
    }

    @Test
    void readOnlyRequestDoesNotTouchApprovalPendingTicket() {
        String orderNo = createDeliveredOrder();
        String conversationId = "test-p02-readonly-" + UUID.randomUUID();
        ChatResponse refund = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我要退款，订单 " + orderNo));
        assertThat(refund.requiresApproval()).isTrue();
        Ticket refundTicket = ticketService.getByTicketNo(refund.ticketNo());
        assertThat(refundTicket.getStatus()).isEqualTo(TicketStatus.WAITING_APPROVAL);

        ChatResponse order = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "订单 " + orderNo + " 到哪了"));
        assertThat(order.intent()).isEqualTo(Intent.ORDER);
        assertThat(order.ticketNo()).isNotEqualTo(refund.ticketNo());
        assertThat(ticketService.getByTicketNo(refund.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.WAITING_APPROVAL);

        ChatResponse knowledge = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "你们的退货政策是什么？"));
        assertThat(knowledge.intent()).isEqualTo(Intent.KNOWLEDGE);
        assertThat(knowledge.ticketNo()).isEqualTo(order.ticketNo());
        assertThat(ticketService.getByTicketNo(refund.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.WAITING_APPROVAL);
    }

    @Test
    void approvalCanStillBeDecidedAfterTicketWasResolved() {
        String orderNo = createDeliveredOrder();
        String conversationId = "test-p02-resolved-" + UUID.randomUUID();
        ChatResponse refund = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我要退款，订单 " + orderNo));
        assertThat(refund.requiresApproval()).isTrue();

        ticketService.updateStatus(refund.ticketNo(),
                new UpdateTicketStatusRequest(TicketStatus.RESOLVED, "人工提前结单", "admin"));
        assertThat(ticketService.getByTicketNo(refund.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.RESOLVED);

        var decided = approvalService.decide(refund.approvalNo(),
                new ApprovalDecisionRequest(true, "test-admin", "符合退款条件"));
        assertThat(decided.status()).isEqualTo(ApprovalStatus.APPROVED);

        RefundRequest updatedRefund = refundRepository.findByRefundNo(refund.refundNo()).orElseThrow();
        assertThat(updatedRefund.getStatus()).isEqualTo(RefundStatus.APPROVED);
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.REFUNDING);
        assertThat(outboxRepository
                .findByEventTypeAndAggregateKey(OutboxService.REFUND_EXECUTION_REQUESTED, refund.refundNo()))
                .isPresent();

        Ticket ticket = ticketService.getByTicketNo(refund.ticketNo());
        assertThat(ticket.getStatus()).isEqualTo(TicketStatus.RESOLVED);
        assertThat(ticket.getResolution())
                .contains("人工提前结单")
                .contains("审批通过")
                .contains("退款处理中");
        assertThat(ticketService.messages(conversationId))
                .filteredOn(message -> message.role() == MessageRole.SYSTEM)
                .extracting(MessageView::content)
                .anyMatch(content -> content.contains("人工审批通过") && content.contains("执行队列"));
    }

    @Test
    void approvalCanStillBeRejectedAfterTicketWasClosed() {
        String orderNo = createDeliveredOrder();
        String conversationId = "test-p02-closed-" + UUID.randomUUID();
        ChatResponse refund = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我要退款，订单 " + orderNo));
        assertThat(refund.requiresApproval()).isTrue();

        ticketService.updateStatus(refund.ticketNo(),
                new UpdateTicketStatusRequest(TicketStatus.CLOSED, "人工关闭", "admin"));
        assertThat(ticketService.getByTicketNo(refund.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.CLOSED);

        var decided = approvalService.decide(refund.approvalNo(),
                new ApprovalDecisionRequest(false, "test-admin", "不符合退款条件"));
        assertThat(decided.status()).isEqualTo(ApprovalStatus.REJECTED);

        RefundRequest updatedRefund = refundRepository.findByRefundNo(refund.refundNo()).orElseThrow();
        assertThat(updatedRefund.getStatus()).isEqualTo(RefundStatus.REJECTED);
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.DELIVERED);

        Ticket ticket = ticketService.getByTicketNo(refund.ticketNo());
        assertThat(ticket.getStatus()).isEqualTo(TicketStatus.CLOSED);
        assertThat(ticket.getResolution())
                .contains("人工关闭")
                .contains("审批驳回");
        assertThat(ticketService.messages(conversationId))
                .filteredOn(message -> message.role() == MessageRole.SYSTEM)
                .extracting(MessageView::content)
                .anyMatch(content -> content.contains("人工审批驳回") && content.contains("不符合退款条件"));
    }

    private String createDeliveredOrder() {
        String orderNo = "ORD-P02" + System.nanoTime();
        Instant now = Instant.now();
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo("CUST-001");
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("66.00"));
        order.setCurrency("CNY");
        order.setItemSummary("状态机测试商品 x1");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        orderRepository.save(order);
        return orderNo;
    }
}
