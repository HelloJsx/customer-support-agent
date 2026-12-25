package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.model.dto.approval.ApprovalDecisionRequest;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.ticket.CreateTicketRequest;
import com.support.agent.model.dto.ticket.UpdateTicketStatusRequest;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.ApprovalActionType;
import com.support.agent.model.enums.ApprovalStatus;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.model.enums.TicketPriority;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.RefundRequestRepository;
import com.support.agent.service.AgentTraceService;
import com.support.agent.service.ApprovalService;
import com.support.agent.service.TicketService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class ApprovalAndTicketStateTest {

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private ApprovalService approvalService;
    @Autowired
    private RefundRequestRepository refundRepository;
    @Autowired
    private TicketService ticketService;
    @Autowired
    private AgentTraceService agentTraceService;
    @Autowired
    private CustomerOrderRepository orderRepository;

    @Test
    void concurrentDecisionsExecuteSensitiveActionAtMostOnce() throws Exception {
        String orderNo = "ORD-9" + (System.nanoTime() % 1_000_000_000L);
        Instant now = Instant.now();
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo("CUST-001");
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("19.90"));
        order.setCurrency("CNY");
        order.setItemSummary("并发审批测试商品 x1");
        order.setTrackingNo("SF-CONC-001");
        order.setCarrier("顺丰速运");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        orderRepository.save(order);

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-approval-concurrent-" + UUID.randomUUID(),
                "我要退款，订单 " + orderNo));
        assertThat(response.requiresApproval()).isTrue();

        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejectedAsDuplicate = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> futures = List.of(
                    executor.submit(() -> decideConcurrently(response.approvalNo(), true, start,
                            succeeded, rejectedAsDuplicate)),
                    executor.submit(() -> decideConcurrently(response.approvalNo(), false, start,
                            succeeded, rejectedAsDuplicate)));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(succeeded.get()).isEqualTo(1);
        assertThat(rejectedAsDuplicate.get()).isEqualTo(1);
        var approval = approvalService.get(response.approvalNo());
        assertThat(approval.status()).isNotEqualTo(ApprovalStatus.PENDING);
        RefundRequest refund = refundRepository.findByRefundNo(response.refundNo()).orElseThrow();
        CustomerOrder reloaded = orderRepository.findByOrderNo(orderNo).orElseThrow();
        if (approval.status() == ApprovalStatus.APPROVED) {
            assertThat(refund.getStatus()).isEqualTo(RefundStatus.APPROVED);
            assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.REFUNDING);
        } else {
            assertThat(refund.getStatus()).isEqualTo(RefundStatus.REJECTED);
            assertThat(reloaded.getStatus()).isEqualTo(OrderStatus.DELIVERED);
        }
    }

    private void decideConcurrently(String approvalNo, boolean approved, CountDownLatch start,
                                    AtomicInteger succeeded, AtomicInteger rejectedAsDuplicate) {
        try {
            start.await(5, TimeUnit.SECONDS);
            approvalService.decide(approvalNo,
                    new ApprovalDecisionRequest(approved, approved ? "admin-a" : "admin-b", "并发决策测试"));
            succeeded.incrementAndGet();
        } catch (BusinessException ex) {
            if (ex.getMessage() != null && ex.getMessage().contains("已处理")) {
                rejectedAsDuplicate.incrementAndGet();
            } else {
                throw ex;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    @Test
    void rejectedApprovalCannotBeDecidedTwice() {
        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-approval-idempotent-" + UUID.randomUUID(),
                "我要退款，订单 ORD-2026002"));
        assertThat(response.requiresApproval()).isTrue();

        var rejected = approvalService.decide(response.approvalNo(),
                new ApprovalDecisionRequest(false, "test-admin", "不符合退款条件"));
        assertThat(rejected.status()).isEqualTo(ApprovalStatus.REJECTED);
        RefundRequest refund = refundRepository.findByRefundNo(response.refundNo()).orElseThrow();
        assertThat(refund.getStatus()).isEqualTo(RefundStatus.REJECTED);
        assertThat(ticketService.getByTicketNo(response.ticketNo()).getStatus())
                .isEqualTo(TicketStatus.IN_PROGRESS);

        assertThatThrownBy(() -> approvalService.decide(response.approvalNo(),
                new ApprovalDecisionRequest(true, "other-admin", "重复决策")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("已处理");
        assertThat(refundRepository.findByRefundNo(response.refundNo()).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.REJECTED);
    }

    @Test
    void unknownApprovalActionFailsClosedAndRemainsPending() {
        Ticket ticket = ticketService.createTicket(new CreateTicketRequest(
                "CUST-001", null, "订单更新审批", "测试未支持动作", Intent.ORDER, TicketPriority.NORMAL));
        var request = approvalService.request(ApprovalActionType.ORDER_UPDATE, ticket.getId(),
                ticket.getConversationId(), "更新订单地址", Map.of("orderNo", "ORD-2026001"), "test");

        assertThatThrownBy(() -> approvalService.decide(request.getApprovalNo(),
                new ApprovalDecisionRequest(true, "test-admin", "测试")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("暂不支持");
        assertThat(approvalService.get(request.getApprovalNo()).status()).isEqualTo(ApprovalStatus.PENDING);
    }

    @Test
    void ticketStateMachineRejectsIllegalTransitionsAndRecordsManualChange() {
        Ticket ticket = ticketService.createTicket(new CreateTicketRequest(
                "CUST-001", null, "状态机测试", "测试非法流转", Intent.ORDER, TicketPriority.NORMAL));

        Ticket inProgress = ticketService.updateStatus(ticket.getTicketNo(),
                new UpdateTicketStatusRequest(TicketStatus.IN_PROGRESS, null, "agent-1"));
        assertThat(inProgress.getStatus()).isEqualTo(TicketStatus.IN_PROGRESS);

        Ticket resolved = ticketService.updateStatus(ticket.getTicketNo(),
                new UpdateTicketStatusRequest(TicketStatus.RESOLVED, "已处理", null));
        assertThat(resolved.getStatus()).isEqualTo(TicketStatus.RESOLVED);
        assertThat(resolved.getClosedAt()).isNotNull();
        assertThat(agentTraceService.byTicket(ticket.getId()))
                .filteredOn(step -> "status_change".equals(step.action()))
                .hasSize(2);

        assertThatThrownBy(() -> ticketService.updateStatus(ticket.getTicketNo(),
                new UpdateTicketStatusRequest(TicketStatus.IN_PROGRESS, null, null)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不允许");

        Ticket closed = ticketService.updateStatus(ticket.getTicketNo(),
                new UpdateTicketStatusRequest(TicketStatus.CLOSED, "已关闭", null));
        assertThat(closed.getStatus()).isEqualTo(TicketStatus.CLOSED);
        assertThatThrownBy(() -> ticketService.updateStatus(ticket.getTicketNo(),
                new UpdateTicketStatusRequest(TicketStatus.RESOLVED, null, null)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不允许");
    }
}
