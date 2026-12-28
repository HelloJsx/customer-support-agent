package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.repository.CustomerOrderRepository;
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
class MultiTurnConversationTest {

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private CustomerOrderRepository orderRepository;
    @Autowired
    private TicketService ticketService;

    @Test
    void followUpRefundRequestInheritsOrderNumberFromSlot() {
        String orderNo = createDeliveredOrder();
        String conversationId = "test-p11-refund-followup-" + UUID.randomUUID();

        ChatResponse first = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "帮我查一下订单 " + orderNo + " 到哪了"));
        assertThat(first.intent()).isEqualTo(Intent.ORDER);
        assertThat(first.answer()).contains(orderNo);

        ChatResponse second = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "帮我退了吧"));

        assertThat(second.intent()).isEqualTo(Intent.REFUND);
        assertThat(second.requiresApproval()).isTrue();
        assertThat(second.approvalNo()).isNotBlank();
        assertThat(second.toolsUsed()).anyMatch(tool -> tool.startsWith("draftRefund(" + orderNo + ")"));
        assertThat(second.answer()).contains("人工审批");
    }

    @Test
    void notWantedFollowUpInheritsOrderNumberFromSlot() {
        String orderNo = createDeliveredOrder();
        String conversationId = "test-p11-refund-colloquial-" + UUID.randomUUID();

        ChatResponse first = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "帮我查一下订单 " + orderNo + " 到哪了"));
        assertThat(first.intent()).isEqualTo(Intent.ORDER);

        ChatResponse second = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "不想要了"));

        assertThat(second.intent()).isEqualTo(Intent.REFUND);
        assertThat(second.requiresApproval()).isTrue();
        assertThat(second.toolsUsed()).anyMatch(tool -> tool.startsWith("draftRefund(" + orderNo + ")"));
    }

    @Test
    void orderFollowUpInheritsOrderNumberFromSlot() {
        String orderNo = createDeliveredOrder();
        String conversationId = "test-p11-order-followup-" + UUID.randomUUID();

        ChatResponse first = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "帮我查一下订单 " + orderNo + " 到哪了"));
        assertThat(first.intent()).isEqualTo(Intent.ORDER);

        ChatResponse second = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "那物流呢"));

        assertThat(second.intent()).isEqualTo(Intent.ORDER);
        assertThat(second.ticketNo()).isEqualTo(first.ticketNo());
        assertThat(second.answer()).contains(orderNo).contains("已签收");
        assertThat(second.toolsUsed()).anyMatch(tool -> tool.startsWith("queryOrder(" + orderNo + ")"));
    }

    @Test
    void pendingRefundClarificationRoutesNextOrderNumberReplyToRefund() {
        String orderNo = createDeliveredOrder();
        String conversationId = "test-p11-refund-clarify-" + UUID.randomUUID();

        ChatResponse askForOrder = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "我要退款"));
        assertThat(askForOrder.intent()).isEqualTo(Intent.REFUND);
        assertThat(askForOrder.requiresApproval()).isFalse();
        assertThat(askForOrder.answer()).contains("订单号");

        ChatResponse followUp = orchestrator.chat(new ChatRequest("CUST-001", conversationId, orderNo));

        assertThat(followUp.intent()).isEqualTo(Intent.REFUND);
        assertThat(followUp.requiresApproval()).isTrue();
        assertThat(followUp.ticketNo()).isEqualTo(askForOrder.ticketNo());
        assertThat(followUp.toolsUsed()).anyMatch(tool -> tool.startsWith("draftRefund(" + orderNo + ")"));
    }

    @Test
    void pendingOrderClarificationRoutesNextOrderNumberReplyToOrder() {
        String orderNo = createDeliveredOrder();
        String conversationId = "test-p11-order-clarify-" + UUID.randomUUID();

        ChatResponse askForOrder = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "帮我查一下物流"));
        assertThat(askForOrder.intent()).isEqualTo(Intent.ORDER);
        assertThat(askForOrder.answer()).contains("订单号");

        ChatResponse followUp = orchestrator.chat(new ChatRequest("CUST-001", conversationId, orderNo));

        assertThat(followUp.intent()).isEqualTo(Intent.ORDER);
        assertThat(followUp.ticketNo()).isEqualTo(askForOrder.ticketNo());
        assertThat(followUp.answer()).contains(orderNo).contains("已签收");
    }

    @Test
    void humanApprovalQuestionIsNotEscalated() {
        String conversationId = "test-p11-human-approval-" + UUID.randomUUID();

        ChatResponse response = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "人工审批要多久？"));

        assertThat(response.intent()).isEqualTo(Intent.KNOWLEDGE);
        Ticket ticket = ticketService.getByTicketNo(response.ticketNo());
        assertThat(ticket.getStatus()).isNotEqualTo(TicketStatus.ESCALATED);
        assertThat(ticket.getIntent()).isEqualTo(Intent.KNOWLEDGE);
    }

    @Test
    void unknownIntentAsksForClarificationWithoutEscalating() {
        String conversationId = "test-p11-unknown-" + UUID.randomUUID();

        ChatResponse response = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "在吗"));

        assertThat(response.intent()).isEqualTo(Intent.UNKNOWN);
        assertThat(response.toolsUsed()).isEmpty();
        assertThat(response.answer()).contains("补充").contains("例如");
        Ticket ticket = ticketService.getByTicketNo(response.ticketNo());
        assertThat(ticket.getStatus()).isNotEqualTo(TicketStatus.ESCALATED);
        assertThat(ticket.getIntent()).isEqualTo(Intent.UNKNOWN);
    }

    @Test
    void repeatedIntentReusesSameTicket() {
        String conversationId = "test-p11-reuse-" + UUID.randomUUID();

        ChatResponse firstRefund = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "我要退款"));
        ChatResponse secondRefund = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "我要退款"));
        assertThat(firstRefund.intent()).isEqualTo(Intent.REFUND);
        assertThat(secondRefund.intent()).isEqualTo(Intent.REFUND);
        assertThat(secondRefund.ticketNo()).isEqualTo(firstRefund.ticketNo());

        ChatResponse firstOrder = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "我的订单到哪了"));
        ChatResponse secondOrder = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "订单物流查一下"));
        assertThat(firstOrder.intent()).isEqualTo(Intent.ORDER);
        assertThat(secondOrder.intent()).isEqualTo(Intent.ORDER);
        assertThat(secondOrder.ticketNo()).isEqualTo(firstOrder.ticketNo());
        assertThat(firstOrder.ticketNo()).isNotEqualTo(firstRefund.ticketNo());
    }

    private String createDeliveredOrder() {
        String orderNo = "ORD-P11" + System.nanoTime();
        Instant now = Instant.now();
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo("CUST-001");
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("88.00"));
        order.setCurrency("CNY");
        order.setItemSummary("多轮上下文测试商品 x1");
        order.setTrackingNo("SF-P11");
        order.setCarrier("顺丰速运");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        orderRepository.save(order);
        return orderNo;
    }
}
