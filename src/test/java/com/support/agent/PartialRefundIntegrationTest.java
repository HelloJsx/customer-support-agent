package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.agent.ConversationContextState;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.RefundRejectionException;
import com.support.agent.model.dto.approval.ApprovalDecisionRequest;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.refund.RefundDraftView;
import com.support.agent.model.dto.ticket.CreateTicketRequest;
import com.support.agent.model.entity.ApprovalRequest;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.ApprovalStatus;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.PendingClarification;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.repository.ApprovalRequestRepository;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.OutboxEventRepository;
import com.support.agent.repository.RefundRequestRepository;
import com.support.agent.service.ApprovalService;
import com.support.agent.service.ConversationContextStore;
import com.support.agent.service.OutboxService;
import com.support.agent.service.RefundOutboxProcessor;
import com.support.agent.service.RefundService;
import com.support.agent.service.TicketService;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class PartialRefundIntegrationTest {

    private static final SecureRandom RANDOM = new SecureRandom();

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private ApprovalService approvalService;
    @Autowired
    private RefundService refundService;
    @Autowired
    private RefundOutboxProcessor refundOutboxProcessor;
    @Autowired
    private CustomerOrderRepository orderRepository;
    @Autowired
    private RefundRequestRepository refundRepository;
    @Autowired
    private ApprovalRequestRepository approvalRepository;
    @Autowired
    private OutboxEventRepository outboxRepository;
    @Autowired
    private TicketService ticketService;
    @Autowired
    private ConversationContextStore conversationContextStore;
    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void partialRefundIsCappedByServerAndOrderProgressesToPartiallyRefundedThenRefunded() {
        String orderNo = newOrderNo();
        createOrder(orderNo, new BigDecimal("100.00"));

        ChatResponse first = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-partial-1-" + UUID.randomUUID(),
                "订单 " + orderNo + " 申请部分退款 30 元"));
        assertThat(first.intent()).isEqualTo(Intent.REFUND);
        assertThat(first.requiresApproval()).isTrue();
        RefundRequest firstRefund = refundRepository.findByRefundNo(first.refundNo()).orElseThrow();
        assertThat(firstRefund.getAmount()).isEqualByComparingTo("30.00");
        assertThat(firstRefund.getStatus()).isEqualTo(RefundStatus.PENDING_APPROVAL);

        ApprovalRequest firstApproval = approvalService.getEntity(first.approvalNo());
        ObjectNode payload = readPayload(firstApproval);
        assertThat(payload.get("amount").decimalValue()).isEqualByComparingTo("30.00");

        approveAndExecute(first.approvalNo(), first.refundNo());

        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PARTIALLY_REFUNDED);
        assertThat(refundRepository.findByRefundNo(first.refundNo()).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.EXECUTED);
        assertThat(refundService.checkEligibility(orderNo, "CUST-001").maxAmount())
                .isEqualByComparingTo("70.00");

        // Exceeding the remaining refundable amount is rejected server-side.
        ChatResponse tooMuch = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-partial-over-" + UUID.randomUUID(),
                "订单 " + orderNo + " 申请部分退款 80 元"));
        assertThat(tooMuch.requiresApproval()).isFalse();
        assertThat(tooMuch.answer()).contains("超过可退上限").contains("70.00");
        assertThat(openRefunds(orderNo)).isEmpty();

        // Refunding the remaining amount completes the order.
        ChatResponse second = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-partial-2-" + UUID.randomUUID(),
                "订单 " + orderNo + " 申请部分退款 70 元"));
        assertThat(second.requiresApproval()).isTrue();
        RefundRequest secondRefund = refundRepository.findByRefundNo(second.refundNo()).orElseThrow();
        assertThat(secondRefund.getAmount()).isEqualByComparingTo("70.00");
        approveAndExecute(second.approvalNo(), second.refundNo());

        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.REFUNDED);
        assertThat(refundService.checkEligibility(orderNo, "CUST-001").eligible()).isFalse();

        ChatResponse afterFull = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-partial-done-" + UUID.randomUUID(),
                "订单 " + orderNo + " 我要退款"));
        assertThat(afterFull.requiresApproval()).isFalse();
        assertThat(afterFull.toolsUsed()).anyMatch(tool -> tool.startsWith("checkRefundEligibility("));
        assertThat(openRefunds(orderNo)).isEmpty();
    }

    @Test
    void tamperedApprovalPayloadAmountIsRejectedWithoutExecution() throws Exception {
        String orderNo = newOrderNo();
        createOrder(orderNo, new BigDecimal("100.00"));
        Ticket ticket = ticketService.createTicket(new CreateTicketRequest(
                "CUST-001", "test-tamper-" + UUID.randomUUID(), "退款", "部分退款", Intent.REFUND, null));
        RefundDraftView draft = refundService.createDraft(
                orderNo, "CUST-001", "部分退款", ticket.getId(), ticket.getConversationId(),
                new BigDecimal("20.00"));
        ApprovalRequest approval = approvalService.getEntity(draft.approvalNo());
        ObjectNode payload = readPayload(approval);
        payload.put("amount", new BigDecimal("1.00"));
        approval.setPayload(objectMapper.writeValueAsString(payload));
        approvalRepository.saveAndFlush(approval);

        assertThatThrownBy(() -> approvalService.decide(draft.approvalNo(),
                new ApprovalDecisionRequest(true, "test-admin", "ok")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("金额");

        assertThat(approvalRepository.findByApprovalNo(draft.approvalNo()).orElseThrow().getStatus())
                .isEqualTo(ApprovalStatus.PENDING);
        assertThat(refundRepository.findByRefundNo(draft.refundNo()).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.PENDING_APPROVAL);
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.DELIVERED);
        assertThat(outboxRepository.findByEventTypeAndAggregateKey(
                OutboxService.REFUND_EXECUTION_REQUESTED, draft.refundNo())).isEmpty();
    }

    @Test
    void invalidPartialAmountsAreRejectedBeforeAnyRowsAreWritten() {
        String orderNo = newOrderNo();
        createOrder(orderNo, new BigDecimal("100.00"));
        Ticket ticket = ticketService.createTicket(new CreateTicketRequest(
                "CUST-001", "test-invalid-amount-" + UUID.randomUUID(), "退款", "退款", Intent.REFUND, null));

        assertThatThrownBy(() -> refundService.createDraft(orderNo, "CUST-001", "0",
                ticket.getId(), ticket.getConversationId(), BigDecimal.ZERO))
                .isInstanceOf(RefundRejectionException.class)
                .hasMessageContaining("大于 0");
        assertThatThrownBy(() -> refundService.createDraft(orderNo, "CUST-001", "too much",
                ticket.getId(), ticket.getConversationId(), new BigDecimal("100.01")))
                .isInstanceOf(RefundRejectionException.class)
                .hasMessageContaining("超过可退上限");
        assertThatThrownBy(() -> refundService.createDraft(orderNo, "CUST-001", "scale",
                ticket.getId(), ticket.getConversationId(), new BigDecimal("10.123")))
                .isInstanceOf(RefundRejectionException.class)
                .hasMessageContaining("两位小数");

        assertThat(openRefunds(orderNo)).isEmpty();
        assertThat(orderRepository.findByOrderNo(orderNo).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.DELIVERED);
    }

    @Test
    void exchangeRequestDoesNotCreateRefundDraft() {
        String orderNo = newOrderNo();
        createOrder(orderNo, new BigDecimal("100.00"));
        long outboxBefore = outboxRepository.count();

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-exchange-" + UUID.randomUUID(),
                "订单 " + orderNo + " 我要换货"));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isFalse();
        assertThat(response.refundNo()).isNull();
        assertThat(response.answer()).contains("换货").contains("转人工").doesNotContain("审批单号");
        assertThat(allRefunds(orderNo)).isEmpty();
        assertThat(approvalsForTicket(response.ticketNo())).isEmpty();
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
    }

    @Test
    void explicitAmountWithoutPartialKeywordIsUsedAndNotExpanded() {
        String orderNo = newOrderNo();
        createOrder(orderNo, new BigDecimal("100.00"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-explicit-amount-" + UUID.randomUUID(),
                "订单 " + orderNo + " 申请退款30元"));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isTrue();
        RefundRequest refund = refundRepository.findByRefundNo(response.refundNo()).orElseThrow();
        assertThat(refund.getAmount()).isEqualByComparingTo("30.00");
        assertThat(refund.getStatus()).isEqualTo(RefundStatus.PENDING_APPROVAL);
        assertThat(readPayload(approvalService.getEntity(response.approvalNo()))
                .get("amount").decimalValue()).isEqualByComparingTo("30.00");
        assertThat(allRefunds(orderNo)).hasSize(1);
        assertThat(approvalsForTicket(response.ticketNo())).hasSize(1);
        assertThat(outboxRepository.findByEventTypeAndAggregateKey(
                OutboxService.REFUND_EXECUTION_REQUESTED, response.refundNo())).isEmpty();
    }

    @Test
    void partialRefundWithoutAmountAsksForAmountAndCreatesNoDraft() {
        String orderNo = newOrderNo();
        createOrder(orderNo, new BigDecimal("100.00"));
        String conversationId = "test-partial-missing-" + UUID.randomUUID();
        long outboxBefore = outboxRepository.count();

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "订单 " + orderNo + " 申请部分退款"));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isFalse();
        assertThat(response.refundNo()).isNull();
        assertThat(response.answer()).contains("请提供具体的部分退款金额");
        assertThat(allRefunds(orderNo)).isEmpty();
        assertThat(approvalsForTicket(response.ticketNo())).isEmpty();
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
        ConversationContextState state = conversationContextStore.get(conversationId);
        assertThat(state.pendingClarification())
                .isEqualTo(PendingClarification.AWAITING_REFUND_AMOUNT);
        assertThat(state.lastOrderNo()).isEqualTo(orderNo);
    }

    @Test
    void partialRefundWithExplicitAmountIsPreserved() {
        String orderNo = newOrderNo();
        createOrder(orderNo, new BigDecimal("100.00"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-partial-explicit-" + UUID.randomUUID(),
                "订单 " + orderNo + " 申请部分退款30元"));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isTrue();
        RefundRequest refund = refundRepository.findByRefundNo(response.refundNo()).orElseThrow();
        assertThat(refund.getAmount()).isEqualByComparingTo("30.00");
        assertThat(readPayload(approvalService.getEntity(response.approvalNo()))
                .get("amount").decimalValue()).isEqualByComparingTo("30.00");
        assertThat(allRefunds(orderNo)).hasSize(1);
        assertThat(approvalsForTicket(response.ticketNo())).hasSize(1);
        assertThat(outboxRepository.findByEventTypeAndAggregateKey(
                OutboxService.REFUND_EXECUTION_REQUESTED, response.refundNo())).isEmpty();
    }

    @Test
    void negatedRefundWithRepairRequestDoesNotCreateRefundDraft() {
        String orderNo = newOrderNo();
        createOrder(orderNo, new BigDecimal("100.00"));
        long outboxBefore = outboxRepository.count();

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-negated-repair-" + UUID.randomUUID(),
                "订单 " + orderNo + " 不要退款，我要维修"));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isFalse();
        assertThat(response.refundNo()).isNull();
        assertThat(response.answer()).contains("不办理退款").contains("维修").contains("转人工")
                .doesNotContain("已为您创建退款草稿");
        assertThat(allRefunds(orderNo)).isEmpty();
        assertThat(approvalsForTicket(response.ticketNo())).isEmpty();
        assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
    }

    @Test
    void partialRefundAsksForAmountThenUsesPendingOrderOnFollowUp() {
        String orderNo = newOrderNo();
        createOrder(orderNo, new BigDecimal("100.00"));
        String conversationId = "test-partial-followup-" + UUID.randomUUID();

        ChatResponse first = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "订单 " + orderNo + " 申请部分退款"));
        assertThat(first.requiresApproval()).isFalse();
        assertThat(first.answer()).contains("请提供具体的部分退款金额");
        assertThat(allRefunds(orderNo)).isEmpty();

        ChatResponse followUp = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "30 元"));

        assertThat(followUp.intent()).isEqualTo(Intent.REFUND);
        assertThat(followUp.requiresApproval()).isTrue();
        RefundRequest refund = refundRepository.findByRefundNo(followUp.refundNo()).orElseThrow();
        assertThat(refund.getAmount()).isEqualByComparingTo("30.00");
        assertThat(refund.getOrderNo()).isEqualTo(orderNo);
        assertThat(refund.getStatus()).isEqualTo(RefundStatus.PENDING_APPROVAL);
        assertThat(readPayload(approvalService.getEntity(followUp.approvalNo()))
                .get("amount").decimalValue()).isEqualByComparingTo("30.00");
        assertThat(allRefunds(orderNo)).hasSize(1);
        assertThat(approvalsForTicket(followUp.ticketNo())).hasSize(1);
        assertThat(outboxRepository.findByEventTypeAndAggregateKey(
                OutboxService.REFUND_EXECUTION_REQUESTED, followUp.refundNo())).isEmpty();
    }

    @Test
    void duplicateRequestWithDifferentAmountReusesExistingPendingDraft() {
        String orderNo = newOrderNo();
        createOrder(orderNo, new BigDecimal("100.00"));
        String conversationId = "test-duplicate-different-" + UUID.randomUUID();

        ChatResponse first = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "订单 " + orderNo + " 申请部分退款 30 元"));
        assertThat(first.requiresApproval()).isTrue();

        ChatResponse second = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "订单 " + orderNo + " 申请部分退款 50 元"));

        assertThat(second.requiresApproval()).isTrue();
        assertThat(second.refundNo()).isEqualTo(first.refundNo());
        assertThat(second.approvalNo()).isEqualTo(first.approvalNo());
        assertThat(second.answer()).contains("已有退款申请").contains("无需重复提交").contains("30.00");
        List<RefundRequest> refunds = allRefunds(orderNo);
        assertThat(refunds).hasSize(1);
        assertThat(refunds.get(0).getAmount()).isEqualByComparingTo("30.00");
        assertThat(approvalsForTicket(second.ticketNo())).hasSize(1);
        assertThat(readPayload(approvalService.getEntity(second.approvalNo()))
                .get("amount").decimalValue()).isEqualByComparingTo("30.00");
        assertThat(outboxRepository.findByEventTypeAndAggregateKey(
                OutboxService.REFUND_EXECUTION_REQUESTED, second.refundNo())).isEmpty();
    }

    @Test
    void ambiguousOrInvalidAmountsDoNotFallBackToFullRefund() {
        String orderNo = newOrderNo();
        createOrder(orderNo, new BigDecimal("100.00"));

        ChatResponse multiple = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-multi-amount-" + UUID.randomUUID(),
                "订单 " + orderNo + " 申请退款 30 元还是 50 元"));
        assertThat(multiple.requiresApproval()).isFalse();
        assertThat(multiple.answer()).contains("多个退款金额");
        assertThat(allRefunds(orderNo)).isEmpty();
        assertThat(approvalsForTicket(multiple.ticketNo())).isEmpty();

        ChatResponse precision = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-precision-" + UUID.randomUUID(),
                "订单 " + orderNo + " 申请退款 10.123 元"));
        assertThat(precision.requiresApproval()).isFalse();
        assertThat(precision.answer()).contains("最多保留两位小数");
        assertThat(allRefunds(orderNo)).isEmpty();
        assertThat(approvalsForTicket(precision.ticketNo())).isEmpty();
    }

    private void approveAndExecute(String approvalNo, String refundNo) {
        approvalService.decide(approvalNo, new ApprovalDecisionRequest(true, "test-admin", "同意"));
        for (int attempt = 0; attempt < 3; attempt++) {
            RefundRequest refund = refundRepository.findByRefundNo(refundNo).orElseThrow();
            if (refund.getStatus() == RefundStatus.EXECUTED) {
                return;
            }
            refundOutboxProcessor.processDueEvents();
        }
        assertThat(refundRepository.findByRefundNo(refundNo).orElseThrow().getStatus())
                .isEqualTo(RefundStatus.EXECUTED);
    }

    private List<RefundRequest> openRefunds(String orderNo) {
        return refundRepository.findByOrderNoInAndStatusIn(List.of(orderNo), EnumSet.of(
                RefundStatus.PENDING_APPROVAL, RefundStatus.APPROVED, RefundStatus.EXECUTING));
    }

    private List<RefundRequest> allRefunds(String orderNo) {
        return refundRepository.findByOrderNoInAndStatusIn(List.of(orderNo),
                EnumSet.allOf(RefundStatus.class));
    }

    private List<ApprovalRequest> approvalsForTicket(String ticketNo) {
        Ticket ticket = ticketService.getByTicketNo(ticketNo);
        return approvalRepository.findByTicketIdOrderByCreatedAtDesc(ticket.getId());
    }

    private ObjectNode readPayload(ApprovalRequest approval) {
        try {
            return (ObjectNode) objectMapper.readTree(approval.getPayload());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void createOrder(String orderNo, BigDecimal amount) {
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo("CUST-001");
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(amount);
        order.setCurrency("CNY");
        order.setItemSummary("部分退款测试商品 x1");
        order.setCarrier("顺丰速运");
        order.setTrackingNo("SF" + Math.abs(RANDOM.nextLong()));
        order.setPaidAt(Instant.now().minus(Duration.ofDays(2)));
        order.setDeliveredAt(Instant.now().minus(Duration.ofDays(1)));
        orderRepository.saveAndFlush(order);
    }

    private String newOrderNo() {
        return "ORD-P" + String.format("%07d", RANDOM.nextInt(10_000_000));
    }
}
