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
import com.support.agent.model.enums.MessageRole;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.OutboxStatus;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.payment.RefundGateway;
import com.support.agent.payment.RefundGatewayRequest;
import com.support.agent.payment.RefundGatewayResult;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "app.refund.outbox.enabled=false",
        "app.refund.outbox.max-retries=3",
        "app.refund.outbox.retry-backoff=0s"
})
@ActiveProfiles("local")
@Import(RefundOutboxRetryTest.GatewayConfig.class)
class RefundOutboxRetryTest {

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
    private ControllableGateway gateway;

    @BeforeEach
    void resetGateway() {
        gateway.reset();
        outboxRepository.deleteAll();
    }

    @Test
    void gatewayFailureIsRetriedWithSameIdempotencyKeyThenSucceeds() {
        RegisteredRefund refund = createAndApproveRefund();
        gateway.failNext(2);

        assertThat(processor.processDueEvents()).isEqualTo(1);
        OutboxEvent retryEvent = event(refund.refundNo());
        assertThat(retryEvent.getStatus()).isEqualTo(OutboxStatus.FAILED);
        assertThat(retryEvent.getRetryCount()).isEqualTo(1);
        assertThat(eventRefund(refund.refundNo()).getStatus()).isEqualTo(RefundStatus.EXECUTING);
        assertThat(orderRepository.findByOrderNo(refund.orderNo()).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.REFUNDING);
        assertThat(ticketService.getByTicketNo(refund.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.IN_PROGRESS);

        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(event(refund.refundNo()).getRetryCount()).isEqualTo(2);
        assertThat(eventRefund(refund.refundNo()).getStatus()).isEqualTo(RefundStatus.EXECUTING);

        assertThat(processor.processDueEvents()).isEqualTo(1);
        OutboxEvent sentEvent = event(refund.refundNo());
        assertThat(sentEvent.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(sentEvent.getLastError()).isNull();
        RefundRequest executed = eventRefund(refund.refundNo());
        assertThat(executed.getStatus()).isEqualTo(RefundStatus.EXECUTED);
        assertThat(executed.getFailureReason()).isNull();
        assertThat(orderRepository.findByOrderNo(refund.orderNo()).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.REFUNDED);
        assertThat(ticketService.getByTicketNo(refund.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.RESOLVED);

        assertThat(gateway.calls()).isEqualTo(3);
        assertThat(gateway.idempotencyKeys()).containsOnly(refund.refundNo());
        assertThat(processor.processDueEvents()).isZero();
    }

    @Test
    void exhaustedFailuresMarkRefundFailedAndEscalateTicket() {
        RegisteredRefund refund = createAndApproveRefund();
        gateway.failAlways();

        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(event(refund.refundNo()).getStatus()).isEqualTo(OutboxStatus.FAILED);
        assertThat(event(refund.refundNo()).getRetryCount()).isEqualTo(2);

        assertThat(processor.processDueEvents()).isEqualTo(1);
        OutboxEvent failedEvent = event(refund.refundNo());
        assertThat(failedEvent.getStatus()).isEqualTo(OutboxStatus.FAILED);
        assertThat(failedEvent.getRetryCount()).isEqualTo(3);
        assertThat(failedEvent.getNextRetryAt()).isNull();
        assertThat(failedEvent.getLastError()).contains("gateway unavailable");

        RefundRequest failed = eventRefund(refund.refundNo());
        assertThat(failed.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(failed.getFailureReason()).contains("gateway unavailable");
        assertThat(failed.getExecutedAt()).isNull();

        Ticket ticket = ticketService.getByTicketNo(refund.ticketNo());
        assertThat(ticket.getStatus()).isEqualTo(TicketStatus.ESCALATED);
        assertThat(ticket.getAssignee()).isEqualTo("human-queue");
        assertThat(ticketService.messages(refund.conversationId()))
                .filteredOn(message -> message.role() == MessageRole.SYSTEM)
                .extracting(MessageView::content)
                .anyMatch(content -> content.contains("退款执行失败") && content.contains("转人工"));

        assertThat(gateway.calls()).isEqualTo(3);
        assertThat(gateway.idempotencyKeys()).containsOnly(refund.refundNo());
        // Dead-lettered events are not retried again.
        assertThat(processor.processDueEvents()).isZero();
        assertThat(gateway.calls()).isEqualTo(3);
    }

    private RegisteredRefund createAndApproveRefund() {
        String suffix = Long.toString(System.nanoTime());
        String orderNo = "ORD-RT" + suffix;
        Instant now = Instant.now();
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo("CUST-001");
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("88.00"));
        order.setCurrency("CNY");
        order.setItemSummary("重试测试商品 x1");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        orderRepository.save(order);

        String conversationId = "test-outbox-" + UUID.randomUUID();
        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我要退款，订单 " + orderNo));
        assertThat(response.requiresApproval()).isTrue();

        approvalService.decide(response.approvalNo(),
                new ApprovalDecisionRequest(true, "test-admin", "符合退款条件"));
        return new RegisteredRefund(response.refundNo(), orderNo, response.ticketNo(), conversationId);
    }

    private OutboxEvent event(String refundNo) {
        return outboxRepository
                .findByEventTypeAndAggregateKey(OutboxService.REFUND_EXECUTION_REQUESTED, refundNo)
                .orElseThrow();
    }

    private RefundRequest eventRefund(String refundNo) {
        return refundRepository.findByRefundNo(refundNo).orElseThrow();
    }

    private record RegisteredRefund(String refundNo, String orderNo, String ticketNo, String conversationId) {
    }

    @TestConfiguration
    static class GatewayConfig {
        @Bean
        @Primary
        ControllableGateway controllableGateway() {
            return new ControllableGateway();
        }
    }

    static class ControllableGateway implements RefundGateway {

        private final AtomicInteger failuresRemaining = new AtomicInteger();
        private volatile boolean failAlways;
        private final AtomicInteger calls = new AtomicInteger();
        private final List<String> idempotencyKeys = new CopyOnWriteArrayList<>();

        void reset() {
            failuresRemaining.set(0);
            failAlways = false;
            calls.set(0);
            idempotencyKeys.clear();
        }

        void failNext(int count) {
            failuresRemaining.set(count);
            failAlways = false;
        }

        void failAlways() {
            failAlways = true;
        }

        int calls() {
            return calls.get();
        }

        List<String> idempotencyKeys() {
            return List.copyOf(idempotencyKeys);
        }

        @Override
        public RefundGatewayResult execute(RefundGatewayRequest request) {
            calls.incrementAndGet();
            idempotencyKeys.add(request.idempotencyKey());
            if (failAlways || failuresRemaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                throw new IllegalStateException("gateway unavailable");
            }
            return RefundGatewayResult.success("TEST-" + request.refundNo());
        }
    }
}
