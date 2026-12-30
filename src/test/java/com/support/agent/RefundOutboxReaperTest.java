package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.model.dto.approval.ApprovalDecisionRequest;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.entity.OutboxEvent;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.entity.Ticket;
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
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "app.refund.outbox.enabled=false",
        "app.refund.outbox.max-retries=3",
        "app.refund.outbox.retry-backoff=0s",
        "app.refund.outbox.processing-timeout=5m"
})
@ActiveProfiles("local")
class RefundOutboxReaperTest {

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
    private RefundOutboxProcessor processor;
    @Autowired
    private TicketService ticketService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetOutbox() {
        outboxRepository.deleteAll();
    }

    @Test
    void staleProcessingEventIsReclaimedAndRetriedToCompletion() {
        RegisteredRefund refund = createAndApproveRefund();
        markProcessing(event(refund.refundNo()).getId(), 0, Instant.now().minus(Duration.ofMinutes(10)));

        assertThat(processor.reclaimStaleEvents()).isEqualTo(1);

        OutboxEvent reclaimed = event(refund.refundNo());
        assertThat(reclaimed.getStatus()).isEqualTo(OutboxStatus.FAILED);
        assertThat(reclaimed.getRetryCount()).isEqualTo(1);
        assertThat(reclaimed.getNextRetryAt()).isNotNull();
        assertThat(reclaimed.getLastError()).contains("超时");
        assertThat(refundRepository.findByRefundNo(refund.refundNo()).orElseThrow().getFailureReason())
                .contains("超时");

        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(event(refund.refundNo()).getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(refundRepository.findByRefundNo(refund.refundNo()).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.EXECUTED);
        assertThat(ticketService.getByTicketNo(refund.ticketNo()).getStatus()).isEqualTo(TicketStatus.RESOLVED);
    }

    @Test
    void staleProcessingEventAtRetryLimitMarksRefundFailedAndEscalatesTicket() {
        RegisteredRefund refund = createAndApproveRefund();
        markProcessing(event(refund.refundNo()).getId(), 2, Instant.now().minus(Duration.ofMinutes(10)));

        assertThat(processor.reclaimStaleEvents()).isEqualTo(1);

        OutboxEvent reclaimed = event(refund.refundNo());
        assertThat(reclaimed.getStatus()).isEqualTo(OutboxStatus.FAILED);
        assertThat(reclaimed.getRetryCount()).isEqualTo(3);
        assertThat(reclaimed.getNextRetryAt()).isNull();
        assertThat(reclaimed.getLastError()).contains("超时");

        RefundRequest failed = refundRepository.findByRefundNo(refund.refundNo()).orElseThrow();
        assertThat(failed.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(failed.getFailureReason()).contains("超时");

        Ticket ticket = ticketService.getByTicketNo(refund.ticketNo());
        assertThat(ticket.getStatus()).isEqualTo(TicketStatus.ESCALATED);
        assertThat(ticket.getAssignee()).isEqualTo("human-queue");
        assertThat(processor.processDueEvents()).isZero();
    }

    @Test
    void freshProcessingEventIsNotReclaimed() {
        RegisteredRefund refund = createAndApproveRefund();
        markProcessing(event(refund.refundNo()).getId(), 0, Instant.now());

        assertThat(processor.reclaimStaleEvents()).isZero();

        OutboxEvent stillProcessing = event(refund.refundNo());
        assertThat(stillProcessing.getStatus()).isEqualTo(OutboxStatus.PROCESSING);
        assertThat(stillProcessing.getRetryCount()).isZero();
    }

    private void markProcessing(UUID eventId, int retryCount, Instant updatedAt) {
        jdbcTemplate.update(
                "update outbox_events set status = ?, retry_count = ?, updated_at = ? where id = ?",
                OutboxStatus.PROCESSING.name(), retryCount,
                OffsetDateTime.ofInstant(updatedAt, ZoneOffset.UTC), eventId);
    }

    private RegisteredRefund createAndApproveRefund() {
        String suffix = Long.toString(System.nanoTime());
        String orderNo = "ORD-RP" + suffix;
        Instant now = Instant.now();
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo("CUST-001");
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("66.00"));
        order.setCurrency("CNY");
        order.setItemSummary("超时回收测试商品 x1");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        orderRepository.save(order);

        String conversationId = "test-outbox-reaper-" + UUID.randomUUID();
        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我要退款，订单 " + orderNo));
        assertThat(response.requiresApproval()).isTrue();
        approvalService.decide(response.approvalNo(),
                new ApprovalDecisionRequest(true, "test-admin", "符合退款条件"));
        return new RegisteredRefund(response.refundNo(), orderNo, response.ticketNo());
    }

    private OutboxEvent event(String refundNo) {
        return outboxRepository
                .findByEventTypeAndAggregateKey(OutboxService.REFUND_EXECUTION_REQUESTED, refundNo)
                .orElseThrow();
    }

    private record RegisteredRefund(String refundNo, String orderNo, String ticketNo) {
    }
}
