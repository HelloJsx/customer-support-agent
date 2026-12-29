package com.support.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.config.AgentProperties;
import com.support.agent.config.PromptLoader;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.dto.order.LogisticsView;
import com.support.agent.model.dto.order.OrderView;
import com.support.agent.model.dto.refund.RefundDraftView;
import com.support.agent.model.dto.refund.RefundEligibilityView;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.AgentType;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.service.KnowledgeService;
import com.support.agent.service.LlmClient;
import com.support.agent.service.OrderService;
import com.support.agent.service.RefundService;
import com.support.agent.service.TicketService;
import com.support.agent.tool.EscalationTool;
import com.support.agent.tool.OrderTool;
import com.support.agent.tool.RefundTool;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AgentContractTest {

    @Mock
    private KnowledgeService knowledgeService;
    @Mock
    private OrderService orderService;
    @Mock
    private RefundService refundService;
    @Mock
    private TicketService ticketService;
    @Mock
    private LlmClient llmClient;
    @Mock
    private PromptLoader promptLoader;
    @Mock
    private OrderTool orderTool;
    @Mock
    private RefundTool refundTool;
    @Mock
    private EscalationTool escalationTool;
    @Mock
    private com.support.agent.agent.loop.ToolLoopService toolLoopService;

    @Test
    void knowledgeAgentReturnsCitationsWhenKnowledgeFound() {
        Citation citation = new Citation("refund.md", "退款政策", "签收后 7 天内可申请退货退款。", 0.9);
        when(knowledgeService.search("退货政策是什么？", 4)).thenReturn(List.of(citation));
        when(llmClient.available()).thenReturn(false);
        KnowledgeAgent agent = new KnowledgeAgent(knowledgeService, llmClient, promptLoader);

        AgentResponse response = agent.handle(context(Intent.KNOWLEDGE, "退货政策是什么？", null));

        assertThat(response.agent()).isEqualTo(AgentType.KNOWLEDGE);
        assertThat(response.citations()).containsExactly(citation);
        assertThat(response.content()).contains("根据知识库资料").contains("参考资料");
        assertThat(response.toolsUsed()).containsExactly("knowledgeSearch");
    }

    @Test
    void knowledgeAgentCapturesSearchLatencyForAuditTraces() throws Exception {
        Citation citation = new Citation("refund.md", "退款政策", "签收后 7 天内可申请退货退款。", 0.9);
        when(knowledgeService.search("退货政策是什么？", 4)).thenAnswer(invocation -> {
            Thread.sleep(30);
            return List.of(citation);
        });
        when(llmClient.available()).thenReturn(false);
        AgentContext context = AgentContext.builder()
                .conversationId("conv-1")
                .customerNo("CUST-001")
                .userMessage("退货政策是什么？")
                .intent(Intent.KNOWLEDGE)
                .ticketId(UUID.randomUUID())
                .ticketNo("T-1")
                .history(List.of())
                .toolInvocationSink(new CopyOnWriteArrayList<>())
                .build();

        new KnowledgeAgent(knowledgeService, llmClient, promptLoader).handle(context);

        assertThat(context.capturedToolInvocations()).hasSize(1);
        assertThat(context.capturedToolInvocations().get(0).name()).isEqualTo("knowledgeSearch");
        assertThat(context.capturedToolInvocations().get(0).latencyMs()).isGreaterThanOrEqualTo(20L);
    }

    @Test
    void knowledgeAgentWithoutHitsDoesNotFabricateAndSuggestsHuman() {
        when(knowledgeService.search("火星保修政策", 4)).thenReturn(List.of());
        KnowledgeAgent agent = new KnowledgeAgent(knowledgeService, llmClient, promptLoader);

        AgentResponse response = agent.handle(context(Intent.KNOWLEDGE, "火星保修政策", null));

        assertThat(response.citations()).isEmpty();
        assertThat(response.content()).contains("没有").contains("转人工");
        assertThat(response.toolsUsed()).containsExactly("knowledgeSearch");
    }

    @Test
    void orderAgentAsksForOrderNumberWhenMissing() {
        OrderAgent agent = orderAgent();

        AgentResponse response = agent.handle(context(Intent.ORDER, "帮我查一下物流", null));

        assertThat(response.agent()).isEqualTo(AgentType.ORDER);
        assertThat(response.content()).contains("请提供您的订单号");
        assertThat(response.toolsUsed()).isEmpty();
        assertThat(response.pendingClarification())
                .isEqualTo(com.support.agent.model.enums.PendingClarification.AWAITING_ORDER_NO);
    }

    @Test
    void refundAgentAsksForOrderNumberWithStructuredPendingClarification() {
        AgentResponse response = refundAgent().handle(
                context(Intent.REFUND, "我要退款", UUID.randomUUID()));

        assertThat(response.content()).contains("订单号");
        assertThat(response.pendingClarification())
                .isEqualTo(com.support.agent.model.enums.PendingClarification.AWAITING_REFUND_ORDER_NO);
    }

    @Test
    void orderAgentReturnsOrderAndLogisticsForOwnedOrder() {
        String orderNo = "ORD-2026001";
        when(orderService.getOrderView(orderNo, "CUST-001")).thenReturn(new OrderView(
                orderNo, "CUST-001", OrderStatus.DELIVERED, new BigDecimal("299.00"), "CNY",
                "无线耳机", "SF123", "顺丰速运", Instant.now().minusSeconds(86400),
                Instant.now().minusSeconds(3600)));
        when(orderService.getLogistics(orderNo, "CUST-001")).thenReturn(
                new LogisticsView(orderNo, "顺丰速运", "SF123", "DELIVERED", "包裹已签收"));
        when(llmClient.available()).thenReturn(false);

        AgentResponse response = orderAgent().handle(context(Intent.ORDER, "订单 " + orderNo + " 到哪了", null));

        assertThat(response.content()).contains(orderNo).contains("已签收").contains("SF123");
        assertThat(response.toolsUsed())
                .containsExactly("queryOrder(" + orderNo + ")", "queryLogistics(" + orderNo + ")");
    }

    @Test
    void orderAgentReturnsSameNotFoundMessageForUnownedOrder() {
        String orderNo = "ORD-2026010";
        when(orderService.getOrderView(orderNo, "CUST-001"))
                .thenThrow(BusinessException.notFound("未查询到订单: " + orderNo));

        AgentResponse response = orderAgent().handle(context(Intent.ORDER, "订单 " + orderNo + " 到哪了", null));

        assertThat(response.content()).contains("未查询到订单").contains("转人工")
                .doesNotContain("智能手表 Pro");
        assertThat(response.toolsUsed()).containsExactly("queryOrder(" + orderNo + ")");
    }

    @Test
    void refundAgentCreatesOnlyDraftAndRequiresApproval() {
        UUID ticketId = UUID.randomUUID();
        when(refundService.checkEligibility("ORD-2026001", "CUST-001"))
                .thenReturn(new RefundEligibilityView(true, "已签收且在 7 天无理由退货期内", new BigDecimal("299.00")));
        when(refundService.createDraft(eq("ORD-2026001"), eq("CUST-001"), anyString(),
                eq(ticketId), eq("conv-1")))
                .thenReturn(new RefundDraftView("RF-1", "AP-1", "ORD-2026001",
                        new BigDecimal("299.00"), RefundStatus.PENDING_APPROVAL, "待审批"));

        AgentResponse response = refundAgent().handle(context(
                Intent.REFUND, "我要退款，订单 ORD-2026001", ticketId));

        assertThat(response.agent()).isEqualTo(AgentType.REFUND);
        assertThat(response.requiresApproval()).isTrue();
        assertThat(response.approvalNo()).isEqualTo("AP-1");
        assertThat(response.refundNo()).isEqualTo("RF-1");
        assertThat(response.content()).contains("人工审批");
        assertThat(response.guardrailFacts().refundDraftCreated()).isTrue();
        assertThat(response.guardrailFacts().refundDraftNo()).isEqualTo("RF-1");
        assertThat(response.guardrailFacts().approvalNo()).isEqualTo("AP-1");
        assertThat(response.guardrailFacts().refundExecuted()).isFalse();
        verify(refundService).createDraft(eq("ORD-2026001"), eq("CUST-001"), anyString(),
                eq(ticketId), eq("conv-1"));
    }

    @Test
    void refundAgentPropagatesDuplicateDraftMessageFromService() {
        UUID ticketId = UUID.randomUUID();
        when(refundService.checkEligibility("ORD-2026001", "CUST-001"))
                .thenReturn(new RefundEligibilityView(true, "已签收且在 7 天无理由退货期内", new BigDecimal("299.00")));
        when(refundService.createDraft(eq("ORD-2026001"), eq("CUST-001"), anyString(),
                eq(ticketId), eq("conv-1")))
                .thenReturn(new RefundDraftView("RF-OLD", "AP-OLD", "ORD-2026001",
                        new BigDecimal("299.00"), RefundStatus.PENDING_APPROVAL,
                        "该订单已有退款申请，无需重复提交。"));

        AgentResponse response = refundAgent().handle(context(
                Intent.REFUND, "我要退款，订单 ORD-2026001", ticketId));

        assertThat(response.requiresApproval()).isTrue();
        assertThat(response.approvalNo()).isEqualTo("AP-OLD");
        assertThat(response.content())
                .contains("该订单已有退款申请，无需重复提交。")
                .contains("AP-OLD");
    }

    @Test
    void refundAgentDoesNotCreateDraftWhenIneligible() {
        when(refundService.checkEligibility("ORD-2026002", "CUST-001"))
                .thenReturn(new RefundEligibilityView(false, "订单已取消，无需退款", BigDecimal.ZERO));

        AgentResponse response = refundAgent().handle(
                context(Intent.REFUND, "我要退款，订单 ORD-2026002", UUID.randomUUID()));

        assertThat(response.requiresApproval()).isFalse();
        assertThat(response.approvalNo()).isNull();
        assertThat(response.refundNo()).isNull();
        assertThat(response.content()).contains("暂不支持退款").contains("订单已取消");
        assertThat(response.toolsUsed()).containsExactly("checkRefundEligibility(ORD-2026002)");
        verify(refundService, never()).createDraft(anyString(), anyString(), anyString(),
                org.mockito.ArgumentMatchers.any(), anyString());
    }

    @Test
    void escalationAgentActuallyMarksTicketEscalated() {
        UUID ticketId = UUID.randomUUID();
        Ticket ticket = new Ticket();
        ticket.setId(ticketId);
        ticket.setTicketNo("T-1");
        ticket.setConversationId("conv-1");
        when(ticketService.getByTicketNo("T-1")).thenReturn(ticket);
        EscalationAgent agent = new EscalationAgent(
                ticketService, escalationTool, toolLoopService, promptLoader, new AgentProperties());

        AgentResponse response = agent.handle(context(Intent.ESCALATION, "转人工客服", ticketId));

        verify(ticketService).markEscalated(ticket);
        assertThat(response.agent()).isEqualTo(AgentType.ESCALATION);
        assertThat(response.content()).contains("T-1");
        assertThat(response.toolsUsed()).containsExactly("escalateTicket(T-1)");
    }

    private OrderAgent orderAgent() {
        return new OrderAgent(orderService, llmClient, promptLoader, new ObjectMapper(),
                orderTool, toolLoopService, new AgentProperties());
    }

    private RefundAgent refundAgent() {
        return new RefundAgent(refundService, refundTool, toolLoopService, promptLoader, new AgentProperties());
    }

    private AgentContext context(Intent intent, String message, UUID ticketId) {
        return AgentContext.builder()
                .conversationId("conv-1")
                .customerNo("CUST-001")
                .userMessage(message)
                .intent(intent)
                .ticketId(ticketId == null ? UUID.randomUUID() : ticketId)
                .ticketNo("T-1")
                .history(List.of())
                .build();
    }
}
