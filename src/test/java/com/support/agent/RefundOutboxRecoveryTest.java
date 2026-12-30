package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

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
import com.support.agent.payment.RefundGatewayUnknownResultException;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.OutboxEventRepository;
import com.support.agent.repository.RefundRequestRepository;
import com.support.agent.service.ApprovalService;
import com.support.agent.service.OutboxService;
import com.support.agent.service.RefundExecutionService;
import com.support.agent.service.RefundOutboxProcessor;
import com.support.agent.service.TicketService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "app.refund.outbox.enabled=false",
        "app.refund.outbox.max-retries=3",
        "app.refund.outbox.retry-backoff=0s",
        "app.refund.outbox.processing-timeout=5m",
        "app.refund.outbox.max-confirmation-attempts=2"
})
@ActiveProfiles("local")
@Import(RefundOutboxRecoveryTest.GatewayConfig.class)
class RefundOutboxRecoveryTest {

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
    private RecoverableGateway gateway;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @MockitoSpyBean
    private RefundExecutionService refundExecutionService;

    @BeforeEach
    void reset() {
        gateway.reset();
        outboxRepository.deleteAll();
    }

    @Test
    void expiredExecutorBeforeGatewayCallIsRecoveredAndStaleVersionCannotWriteBack() {
        RegisteredRefund refund = createAndApproveRefund();
        OutboxEvent event = event(refund.refundNo());
        Instant now = Instant.now();
        assertThat(outboxRepository.claim(event.getId(), OutboxStatus.PROCESSING,
                EnumSet.of(OutboxStatus.NEW, OutboxStatus.FAILED), OutboxStatus.PENDING_CONFIRMATION,
                3, "dead-executor", now.minus(Duration.ofMinutes(1)), now)).isEqualTo(1);
        long staleClaimVersion = outboxRepository.findById(event.getId()).orElseThrow().getClaimVersion();

        assertThat(processor.reclaimStaleEvents()).isEqualTo(1);
        OutboxEvent reclaimed = event(refund.refundNo());
        assertThat(reclaimed.getStatus()).isEqualTo(OutboxStatus.FAILED);
        assertThat(reclaimed.getRetryCount()).isEqualTo(1);
        assertThat(reclaimed.getLeaseExpiresAt()).isNull();

        // The expired executor's write-back must be rejected once the claim version moved on.
        assertThat(outboxRepository.markSent(event.getId(), OutboxStatus.PROCESSING,
                OutboxStatus.SENT, staleClaimVersion, Instant.now())).isZero();
        assertThat(event(refund.refundNo()).getStatus()).isEqualTo(OutboxStatus.FAILED);

        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(event(refund.refundNo()).getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(gateway.executeCalls()).isEqualTo(1);
        assertThat(refundRepository.findByRefundNo(refund.refundNo()).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.EXECUTED);
        assertThat(orderRepository.findByOrderNo(refund.orderNo()).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.REFUNDED);
        assertThat(ticketService.getByTicketNo(refund.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.RESOLVED);
    }

    @Test
    void expiredExecutorAfterGatewayAttemptQueriesChannelAndReconcilesSuccess() {
        RegisteredRefund refund = createAndApproveRefund();
        gateway.queryReturnsSuccess = true;
        OutboxEvent event = event(refund.refundNo());
        Instant now = Instant.now();
        assertThat(outboxRepository.claim(event.getId(), OutboxStatus.PROCESSING,
                EnumSet.of(OutboxStatus.NEW, OutboxStatus.FAILED), OutboxStatus.PENDING_CONFIRMATION,
                3, "dead-executor", now.minus(Duration.ofMinutes(1)), now)).isEqualTo(1);
        long version = outboxRepository.findById(event.getId()).orElseThrow().getClaimVersion();
        assertThat(outboxRepository.markGatewayAttempted(event.getId(), OutboxStatus.PROCESSING,
                version, now, now)).isEqualTo(1);

        assertThat(processor.reclaimStaleEvents()).isEqualTo(1);
        OutboxEvent pending = event(refund.refundNo());
        assertThat(pending.getStatus()).isEqualTo(OutboxStatus.PENDING_CONFIRMATION);
        assertThat(refundRepository.findByRefundNo(refund.refundNo()).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.APPROVED);
        assertThat(refundRepository.findByRefundNo(refund.refundNo()).orElseThrow().getFailureReason())
                .contains("待确认");

        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(gateway.executeCalls()).isZero();
        assertThat(gateway.queryCalls()).isEqualTo(1);
        OutboxEvent sent = event(refund.refundNo());
        assertThat(sent.getStatus()).isEqualTo(OutboxStatus.SENT);
        RefundRequest executed = refundRepository.findByRefundNo(refund.refundNo()).orElseThrow();
        assertThat(executed.getStatus()).isEqualTo(RefundStatus.EXECUTED);
        assertThat(executed.getExternalRefundNo()).isNotBlank();
        assertThat(executed.getFailureReason()).isNull();
        assertThat(orderRepository.findByOrderNo(refund.orderNo()).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.REFUNDED);
        assertThat(ticketService.getByTicketNo(refund.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.RESOLVED);
    }

    @Test
    void unknownOutcomeQueriesChannelThenMovesToManualReconciliationWithoutResend() {
        RegisteredRefund refund = createAndApproveRefund();
        gateway.executeUnknown = true;
        gateway.queryReturnsSuccess = false;

        assertThat(processor.processDueEvents()).isEqualTo(1);
        OutboxEvent pending = event(refund.refundNo());
        assertThat(pending.getStatus()).isEqualTo(OutboxStatus.PENDING_CONFIRMATION);
        assertThat(refundRepository.findByRefundNo(refund.refundNo()).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.EXECUTING);
        assertThat(gateway.executeCalls()).isEqualTo(1);

        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(event(refund.refundNo()).getStatus()).isEqualTo(OutboxStatus.PENDING_CONFIRMATION);
        assertThat(event(refund.refundNo()).getConfirmationAttempts()).isEqualTo(1);

        assertThat(processor.processDueEvents()).isEqualTo(1);
        OutboxEvent manual = event(refund.refundNo());
        assertThat(manual.getStatus()).isEqualTo(OutboxStatus.MANUAL_RECONCILIATION);
        assertThat(manual.getLastError()).contains("人工对账");
        assertThat(gateway.executeCalls()).isEqualTo(1);
        assertThat(gateway.queryCalls()).isEqualTo(2);

        RefundRequest refundRow = refundRepository.findByRefundNo(refund.refundNo()).orElseThrow();
        assertThat(refundRow.getStatus()).isEqualTo(RefundStatus.EXECUTING);
        assertThat(refundRow.getFailureReason()).contains("人工对账");
        Ticket ticket = ticketService.getByTicketNo(refund.ticketNo());
        assertThat(ticket.getStatus()).isEqualTo(TicketStatus.ESCALATED);
        assertThat(ticket.getAssignee()).isEqualTo("human-queue");
        assertThat(ticketService.messages(refund.conversationId()))
                .filteredOn(message -> message.role() == MessageRole.SYSTEM)
                .extracting(MessageView::content)
                .anyMatch(content -> content.contains("人工对账") && content.contains("请勿重复退款"));

        // Manual reconciliation pauses automatic resend.
        assertThat(processor.processDueEvents()).isZero();
        assertThat(gateway.executeCalls()).isEqualTo(1);
        assertThat(gateway.queryCalls()).isEqualTo(2);
    }

    @Test
    void unknownOutcomeWithoutQuerySupportGoesDirectlyToManualReconciliation() {
        RegisteredRefund refund = createAndApproveRefund();
        gateway.querySupported = false;
        gateway.idempotentRetrySupported = false;
        gateway.executeUnknown = true;

        assertThat(processor.processDueEvents()).isEqualTo(1);
        OutboxEvent manual = event(refund.refundNo());
        assertThat(manual.getStatus()).isEqualTo(OutboxStatus.MANUAL_RECONCILIATION);
        assertThat(gateway.executeCalls()).isEqualTo(1);
        assertThat(refundRepository.findByRefundNo(refund.refundNo()).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.EXECUTING);
        assertThat(ticketService.getByTicketNo(refund.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.ESCALATED);
        assertThat(processor.processDueEvents()).isZero();
    }

    @Test
    void unknownOutcomeWithIdempotentRetryOnlyRetriesWithSameKey() {
        RegisteredRefund refund = createAndApproveRefund();
        gateway.querySupported = false;
        gateway.idempotentRetrySupported = true;
        gateway.unknownUntilAttempt = 1;

        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(event(refund.refundNo()).getStatus()).isEqualTo(OutboxStatus.PENDING_CONFIRMATION);

        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(event(refund.refundNo()).getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(gateway.executeCalls()).isEqualTo(2);
        assertThat(gateway.idempotencyKeys()).containsOnly(refund.refundNo());
        assertThat(refundRepository.findByRefundNo(refund.refundNo()).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.EXECUTED);
        assertThat(orderRepository.findByOrderNo(refund.orderNo()).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.REFUNDED);
    }

    @Test
    void gatewaySuccessWithLocalCommitFailureIsRecoveredByQueryWithoutResend() {
        RegisteredRefund refund = createAndApproveRefund();
        gateway.queryReturnsSuccess = true;
        doThrow(new IllegalStateException("database unavailable"))
                .doCallRealMethod()
                .when(refundExecutionService)
                .completeExecution(eq(refund.refundNo()), any(RefundGatewayResult.class));

        assertThatThrownBy(() -> processor.processDueEvents())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("database unavailable");

        // The gateway succeeded but the local commit rolled back: event stays PROCESSING with an
        // owner lease, refund stays EXECUTING, SENT was not persisted.
        OutboxEvent stuck = event(refund.refundNo());
        assertThat(stuck.getStatus()).isEqualTo(OutboxStatus.PROCESSING);
        assertThat(stuck.getGatewayAttemptedAt()).isNotNull();
        assertThat(refundRepository.findByRefundNo(refund.refundNo()).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.EXECUTING);
        assertThat(gateway.executeCalls()).isEqualTo(1);

        expireLease(stuck.getId());
        assertThat(processor.reclaimStaleEvents()).isEqualTo(1);
        assertThat(event(refund.refundNo()).getStatus()).isEqualTo(OutboxStatus.PENDING_CONFIRMATION);

        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(gateway.executeCalls()).isEqualTo(1);
        assertThat(gateway.queryCalls()).isEqualTo(1);
        assertThat(event(refund.refundNo()).getStatus()).isEqualTo(OutboxStatus.SENT);
        RefundRequest executed = refundRepository.findByRefundNo(refund.refundNo()).orElseThrow();
        assertThat(executed.getStatus()).isEqualTo(RefundStatus.EXECUTED);
        assertThat(executed.getFailureReason()).isNull();
        assertThat(orderRepository.findByOrderNo(refund.orderNo()).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.REFUNDED);
        assertThat(ticketService.getByTicketNo(refund.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.RESOLVED);
    }

    private void expireLease(UUID eventId) {
        jdbcTemplate.update("update outbox_events set lease_expires_at = ? where id = ?",
                Instant.now().minus(Duration.ofMinutes(1)), eventId);
    }

    @Test
    void exhaustedFailuresRestoreOrderSoCustomerCanReapply() {
        RegisteredRefund refund = createAndApproveRefund();
        gateway.failAlways = true;

        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(processor.processDueEvents()).isEqualTo(1);
        assertThat(event(refund.refundNo()).getStatus()).isEqualTo(OutboxStatus.FAILED);
        assertThat(refundRepository.findByRefundNo(refund.refundNo()).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.FAILED);
        assertThat(orderRepository.findByOrderNo(refund.orderNo()).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.DELIVERED);
        Ticket ticket = ticketService.getByTicketNo(refund.ticketNo());
        assertThat(ticket.getStatus()).isEqualTo(TicketStatus.ESCALATED);
        assertThat(ticketService.messages(refund.conversationId()))
                .filteredOn(message -> message.role() == MessageRole.SYSTEM)
                .extracting(MessageView::content)
                .anyMatch(content -> content.contains("退款执行失败") && content.contains("重新申请退款"));

        ChatResponse reapply = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-outbox-reapply-" + UUID.randomUUID(),
                "我要退款，订单 " + refund.orderNo()));
        assertThat(reapply.requiresApproval()).isTrue();
        assertThat(reapply.refundNo()).isNotBlank().isNotEqualTo(refund.refundNo());
    }

    private RegisteredRefund createAndApproveRefund() {
        String suffix = Long.toString(System.nanoTime());
        String orderNo = "ORD-RR" + suffix;
        Instant now = Instant.now();
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo("CUST-001");
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("88.00"));
        order.setCurrency("CNY");
        order.setItemSummary("恢复测试商品 x1");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        orderRepository.save(order);

        String conversationId = "test-outbox-recovery-" + UUID.randomUUID();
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

    private record RegisteredRefund(String refundNo, String orderNo, String ticketNo, String conversationId) {
    }

    @TestConfiguration
    static class GatewayConfig {

        @Bean
        @Primary
        RecoverableGateway recoverableGateway() {
            return new RecoverableGateway();
        }
    }

    static class RecoverableGateway implements RefundGateway {

        private final AtomicInteger executeCalls = new AtomicInteger();
        private final AtomicInteger queryCalls = new AtomicInteger();
        private final List<String> idempotencyKeys = new CopyOnWriteArrayList<>();
        volatile boolean querySupported = true;
        volatile boolean idempotentRetrySupported = true;
        volatile boolean executeUnknown;
        volatile boolean queryReturnsSuccess;
        volatile boolean failAlways;
        volatile int unknownUntilAttempt;

        void reset() {
            executeCalls.set(0);
            queryCalls.set(0);
            idempotencyKeys.clear();
            querySupported = true;
            idempotentRetrySupported = true;
            executeUnknown = false;
            queryReturnsSuccess = false;
            failAlways = false;
            unknownUntilAttempt = 0;
        }

        int executeCalls() {
            return executeCalls.get();
        }

        int queryCalls() {
            return queryCalls.get();
        }

        List<String> idempotencyKeys() {
            return List.copyOf(idempotencyKeys);
        }

        @Override
        public RefundGatewayResult execute(RefundGatewayRequest request) {
            int call = executeCalls.incrementAndGet();
            idempotencyKeys.add(request.idempotencyKey());
            if (failAlways) {
                return RefundGatewayResult.failure("channel rejected");
            }
            if (executeUnknown || call <= unknownUntilAttempt) {
                throw new RefundGatewayUnknownResultException("gateway timeout");
            }
            return RefundGatewayResult.success("EXT-" + request.refundNo());
        }

        @Override
        public Optional<RefundGatewayResult> query(RefundGatewayRequest request) {
            queryCalls.incrementAndGet();
            if (queryReturnsSuccess) {
                return Optional.of(RefundGatewayResult.success("EXT-" + request.refundNo()));
            }
            return Optional.empty();
        }

        @Override
        public boolean supportsQuery() {
            return querySupported;
        }

        @Override
        public boolean supportsIdempotentRetry() {
            return idempotentRetrySupported;
        }
    }
}
