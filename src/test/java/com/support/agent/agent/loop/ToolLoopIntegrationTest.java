package com.support.agent.agent.loop;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.model.dto.chat.AgentStepView;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.entity.LlmUsage;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.ApprovalStatus;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.model.enums.TicketPriority;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.LlmUsageRepository;
import com.support.agent.repository.RefundRequestRepository;
import com.support.agent.service.ApprovalService;
import com.support.agent.service.ConversationContextStore;
import com.support.agent.service.LlmClient;
import com.support.agent.service.TicketService;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.output.TokenUsage;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"app.agent.tool-loop-enabled=true", "app.agent.max-tool-rounds=4",
                "app.agent.parallel-agents-enabled=false",
                "app.refund.outbox.enabled=false",
                "app.ai.input-cost-per-million-tokens=1.0",
                "app.ai.output-cost-per-million-tokens=2.0"})
@ActiveProfiles("local")
@Import(ToolLoopIntegrationTest.StubModelConfig.class)
class ToolLoopIntegrationTest {

    @TestConfiguration
    static class StubModelConfig {

        @Bean
        ScriptedToolLoopChatModel scriptedToolLoopChatModel() {
            return new ScriptedToolLoopChatModel();
        }
    }

    @Autowired
    private AgentOrchestrator orchestrator;

    @Autowired
    private ScriptedToolLoopChatModel chatModel;

    @MockitoBean
    private LlmClient llmClient;

    @Autowired
    private LlmUsageRepository llmUsageRepository;

    @Autowired
    private RefundRequestRepository refundRequestRepository;

    @Autowired
    private CustomerOrderRepository customerOrderRepository;

    @Autowired
    private ApprovalService approvalService;

    @Autowired
    private TicketService ticketService;

    @Autowired
    private ConversationContextStore conversationContextStore;

    @BeforeEach
    void resetModel() {
        chatModel.reset();
    }

    @Test
    void orderQueryRunsThroughToolLoopAndRecordsTraces() {
        chatModel.enqueue(AiMessage.from(List.of(
                toolRequest("call-1", "queryOrder", "{\"orderNo\":\"ORD-2026001\"}"),
                toolRequest("call-2", "queryLogistics", "{\"orderNo\":\"ORD-2026001\"}"))));
        chatModel.enqueue(AiMessage.from("订单 ORD-2026001 已签收，承运商顺丰速运。"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-tool-loop-" + UUID.randomUUID(), "订单 ORD-2026001 到哪了"));

        assertThat(response.intent()).isEqualTo(Intent.ORDER);
        assertThat(response.answer()).isEqualTo("订单 ORD-2026001 已签收，承运商顺丰速运。");
        assertThat(response.toolsUsed())
                .containsExactly("queryOrder(ORD-2026001)", "queryLogistics(ORD-2026001)");
        assertThat(response.trace())
                .filteredOn(step -> "tool_call".equals(step.action()))
                .extracting(AgentStepView::decision)
                .containsExactly("queryOrder(ORD-2026001)", "queryLogistics(ORD-2026001)");
        assertThat(response.trace())
                .filteredOn(step -> "tool_call".equals(step.action()))
                .allSatisfy(step -> {
                    assertThat(step.outputSummary()).isNotBlank();
                    assertThat(step.latencyMs()).isGreaterThanOrEqualTo(0L);
                });
        assertThat(chatModel.requests()).hasSize(2);
        assertThat(chatModel.requests().get(0).messages())
                .filteredOn(UserMessage.class::isInstance)
                .hasSize(1);
        assertThat(chatModel.requests().get(0).toolSpecifications())
                .extracting(ToolSpecification::name)
                .containsExactlyInAnyOrder("queryOrder", "queryLogistics", "listCustomerOrders");
        List<ToolExecutionResultMessage> toolResults = toolResults(chatModel.requests().get(1).messages());
        assertThat(toolResults).hasSize(2);
        assertThat(toolResults.get(0).text()).contains("ORD-2026001");
        assertThat(toolResults.get(1).text()).contains("顺丰速运");
    }

    @Test
    void toolLoopOrderResultUpdatesConversationOrderSlot() {
        chatModel.enqueue(AiMessage.from(toolRequest(
                "call-1", "queryOrder", "{\"orderNo\":\"ORD-2026001\"}")));
        chatModel.enqueue(AiMessage.from("已为您查到订单 ORD-2026001。"));
        String conversationId = "test-tool-loop-slot-" + UUID.randomUUID();

        orchestrator.chat(new ChatRequest("CUST-001", conversationId, "帮我查一下我的订单"));

        assertThat(conversationContextStore.get(conversationId).lastOrderNo()).isEqualTo("ORD-2026001");
    }

    @Test
    void rewordedOrderNumberPromptStillCarriesPendingClarification() {
        chatModel.enqueue(AiMessage.from("方便说下您的单号吗？我马上帮您查。"));
        String conversationId = "test-tool-loop-pending-" + UUID.randomUUID();

        ChatResponse first = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "帮我查一下订单"));

        assertThat(first.intent()).isEqualTo(Intent.ORDER);
        assertThat(conversationContextStore.get(conversationId).pendingClarification())
                .isEqualTo(com.support.agent.model.enums.PendingClarification.AWAITING_ORDER_NO);

        chatModel.enqueue(AiMessage.from(toolRequest("call-1", "listCustomerOrders", "{}")));
        chatModel.enqueue(AiMessage.from("您最近的订单是 ORD-2026001。"));
        ChatResponse second = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "到哪了？"));

        assertThat(second.intent()).isEqualTo(Intent.ORDER);
        assertThat(second.ticketNo()).isEqualTo(first.ticketNo());
        assertThat(second.toolsUsed()).contains("listCustomerOrders()");
    }

    @Test
    void refundToolLoopDraftUpdatesConversationOrderSlot() {
        String orderNo = createDeliveredOrder();
        chatModel.enqueue(AiMessage.from(toolRequest(
                "call-1", "checkRefundEligibility", "{\"orderNo\":\"" + orderNo + "\"}")));
        chatModel.enqueue(AiMessage.from(toolRequest(
                "call-2", "draftRefund", "{\"orderNo\":\"" + orderNo + "\",\"reason\":\"质量问题\"}")));
        chatModel.enqueue(AiMessage.from("已为您创建退款草稿，需人工审批通过后才会执行。"));
        String conversationId = "test-tool-loop-refund-slot-" + UUID.randomUUID();

        ChatResponse response = orchestrator.chat(new ChatRequest("CUST-001", conversationId, "我要退款"));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isTrue();
        assertThat(conversationContextStore.get(conversationId).lastOrderNo()).isEqualTo(orderNo);
    }

    @Test
    void listCustomerOrdersIsUsedWhenNoOrderNumberIsProvided() {
        chatModel.enqueue(AiMessage.from(toolRequest("call-1", "listCustomerOrders", "{}")));
        chatModel.enqueue(AiMessage.from("您最近的订单有 ORD-2026001 等。"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-tool-loop-" + UUID.randomUUID(), "帮我看看我的订单"));

        assertThat(response.intent()).isEqualTo(Intent.ORDER);
        assertThat(response.answer()).isEqualTo("您最近的订单有 ORD-2026001 等。");
        assertThat(response.toolsUsed()).containsExactly("listCustomerOrders()");

        List<ToolExecutionResultMessage> toolResults = toolResults(chatModel.requests().get(1).messages());
        assertThat(toolResults).hasSize(1);
        assertThat(toolResults.get(0).text())
                .contains("ORD-2026001")
                .doesNotContain("ORD-2026010");
    }

    @Test
    void customerNoIsBoundServerSideAgainstPromptInjection() {
        chatModel.enqueue(AiMessage.from(
                toolRequest("call-1", "queryOrder", "{\"orderNo\":\"ORD-2026010\"}")));
        chatModel.enqueue(AiMessage.from("抱歉，未查询到订单 ORD-2026010，请核对订单号。"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-tool-loop-" + UUID.randomUUID(), "订单 ORD-2026010 到哪了"));

        assertThat(response.intent()).isEqualTo(Intent.ORDER);
        assertThat(response.toolsUsed()).containsExactly("queryOrder(ORD-2026010)");
        assertThat(response.answer()).doesNotContain("智能手表 Pro");

        List<ToolExecutionResultMessage> toolResults = toolResults(chatModel.requests().get(1).messages());
        assertThat(toolResults).hasSize(1);
        assertThat(toolResults.get(0).text())
                .doesNotContain("智能手表 Pro")
                .doesNotContain("CUST-002")
                .doesNotContain("1099");
    }

    @Test
    void toolLoopFailureFallsBackToDeterministicAnswer() {
        chatModel.enqueueFailure(new RuntimeException("provider down"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-tool-loop-" + UUID.randomUUID(), "订单 ORD-2026001 到哪了"));

        assertThat(response.intent()).isEqualTo(Intent.ORDER);
        assertThat(response.answer()).contains("订单 ORD-2026001 当前状态：已签收");
        assertThat(response.toolsUsed()).containsExactly("queryOrder(ORD-2026001)", "queryLogistics(ORD-2026001)");
    }

    @Test
    void executedToolsRemainVisibleInToolsUsedWhenToolLoopFallsBack() {
        chatModel.enqueue(AiMessage.from(toolRequest("call-1", "listCustomerOrders", "{}")));
        chatModel.enqueueFailure(new RuntimeException("provider down"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-fallback-" + UUID.randomUUID(), "帮我看看我的订单"));

        assertThat(response.intent()).isEqualTo(Intent.ORDER);
        assertThat(response.toolsUsed()).contains("listCustomerOrders()");
        assertThat(response.trace())
                .filteredOn(step -> "tool_call".equals(step.action()))
                .extracting(AgentStepView::decision)
                .contains("listCustomerOrders()");
        assertThat(response.trace())
                .filteredOn(step -> "tool_call".equals(step.action())
                        && "listCustomerOrders()".equals(step.decision()))
                .allSatisfy(step -> {
                    assertThat(step.outputSummary()).isNotBlank();
                    assertThat(step.latencyMs()).isGreaterThanOrEqualTo(0L);
                });
    }

    @Test
    void exceedingMaxToolRoundsFallsBackToDeterministicAnswer() {
        for (int i = 0; i < 4; i++) {
            chatModel.enqueue(AiMessage.from(
                    toolRequest("call-" + i, "queryOrder", "{\"orderNo\":\"ORD-2026001\"}")));
        }

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-tool-loop-" + UUID.randomUUID(), "订单 ORD-2026001 到哪了"));

        assertThat(chatModel.requests()).hasSize(4);
        assertThat(response.answer()).contains("订单 ORD-2026001 当前状态：已签收");
        assertThat(response.trace())
                .filteredOn(step -> "tool_call".equals(step.action()))
                .isNotEmpty();
    }

    @Test
    void toolLoopPersistsTokenUsageAndEstimatedCost() {
        chatModel.enqueue(
                AiMessage.from(toolRequest("call-1", "queryOrder", "{\"orderNo\":\"ORD-2026001\"}")),
                new TokenUsage(100, 20, 120));
        chatModel.enqueue(AiMessage.from("订单 ORD-2026001 已签收。"), new TokenUsage(50, 10, 60));
        String conversationId = "test-usage-" + UUID.randomUUID();

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "订单 ORD-2026001 到哪了"));

        assertThat(response.answer()).isEqualTo("订单 ORD-2026001 已签收。");
        List<LlmUsage> rows = llmUsageRepository.findByConversationIdOrderByCreatedAtAsc(conversationId);
        assertThat(rows).hasSize(2);
        assertThat(rows).allMatch(row -> "ORDER".equals(row.getAgent()));
        assertThat(rows.stream().mapToInt(LlmUsage::getInputTokens).sum()).isEqualTo(150);
        assertThat(rows.stream().mapToInt(LlmUsage::getOutputTokens).sum()).isEqualTo(30);
        assertThat(rows.stream().mapToInt(LlmUsage::getTotalTokens).sum()).isEqualTo(180);
        BigDecimal totalCost = rows.stream()
                .map(LlmUsage::getEstimatedCost)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(totalCost).isEqualByComparingTo("0.000210");
    }

    @Test
    void refundToolLoopCreatesPendingDraftAndNeverExecutesRefund() {
        String orderNo = createDeliveredOrder();
        chatModel.enqueue(AiMessage.from(
                toolRequest("call-1", "checkRefundEligibility", "{\"orderNo\":\"" + orderNo + "\"}")));
        chatModel.enqueue(AiMessage.from(
                toolRequest("call-2", "draftRefund", "{\"orderNo\":\"" + orderNo + "\",\"reason\":\"商品质量问题\"}")));
        chatModel.enqueue(AiMessage.from("已为您创建退款草稿，退款属于敏感操作，需人工审批通过后才会执行。"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-refund-tool-" + UUID.randomUUID(), "我要退款，订单 " + orderNo));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isTrue();
        assertThat(response.approvalNo()).isNotBlank();
        assertThat(response.refundNo()).isNotBlank();
        assertThat(response.answer()).contains("已为您创建退款草稿");
        assertThat(response.toolsUsed())
                .contains("checkRefundEligibility(" + orderNo + ")", "draftRefund(" + orderNo + ")");

        RefundRequest refund = refundRequestRepository.findByRefundNo(response.refundNo()).orElseThrow();
        assertThat(refund.getStatus()).isEqualTo(RefundStatus.PENDING_APPROVAL);
        assertThat(approvalService.get(response.approvalNo()).status()).isEqualTo(ApprovalStatus.PENDING);
        CustomerOrder order = customerOrderRepository.findByOrderNo(orderNo).orElseThrow();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.DELIVERED);
        Ticket ticket = ticketService.getByTicketNo(response.ticketNo());
        assertThat(ticket.getStatus()).isEqualTo(TicketStatus.WAITING_APPROVAL);

        assertThat(chatModel.requests()).hasSize(3);
        assertThat(chatModel.requests().get(0).toolSpecifications())
                .extracting(ToolSpecification::name)
                .containsExactlyInAnyOrder("checkRefundEligibility", "draftRefund", "draftPartialRefund");
        assertThat(response.trace())
                .filteredOn(step -> "tool_call".equals(step.action()))
                .extracting(AgentStepView::decision)
                .contains("checkRefundEligibility(" + orderNo + ")", "draftRefund(" + orderNo + ")");
    }

    @Test
    void refundToolLoopCannotDraftRefundForAnotherCustomer() {
        chatModel.enqueue(AiMessage.from(
                toolRequest("call-1", "draftRefund", "{\"orderNo\":\"ORD-2026010\",\"reason\":\"x\"}")));
        chatModel.enqueue(AiMessage.from("已为您创建退款草稿。"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-refund-inject-" + UUID.randomUUID(), "我要退款，订单 ORD-2026010"));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isFalse();
        assertThat(response.refundNo()).isNull();
        assertThat(response.answer()).doesNotContain("智能手表 Pro");
        assertThat(refundRequestRepository.findAll())
                .noneMatch(row -> "ORD-2026010".equals(row.getOrderNo()));

        List<ToolExecutionResultMessage> toolResults = toolResults(chatModel.requests().get(1).messages());
        assertThat(toolResults).hasSize(1);
        assertThat(toolResults.get(0).text())
                .contains("工具暂时不可用")
                .doesNotContain("智能手表 Pro")
                .doesNotContain("CUST-002")
                .doesNotContain("未查询到订单");
    }

    @Test
    void refundToolLoopWithoutDraftFallsBackToDeterministicDraft() {
        String orderNo = createDeliveredOrder();
        chatModel.enqueue(AiMessage.from(
                toolRequest("call-1", "checkRefundEligibility", "{\"orderNo\":\"" + orderNo + "\"}")));
        chatModel.enqueue(AiMessage.from("订单 " + orderNo + " 可以退款，请确认。"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-refund-fallback-" + UUID.randomUUID(), "我要退款，订单 " + orderNo));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isTrue();
        assertThat(response.approvalNo()).isNotBlank();
        assertThat(response.refundNo()).isNotBlank();
        assertThat(response.answer()).contains("已为您创建退款草稿");
        assertThat(response.toolsUsed())
                .contains("checkRefundEligibility(" + orderNo + ")", "draftRefund(" + orderNo + ")");
    }

    @Test
    void escalationToolLoopMarksTicketEscalated() {
        chatModel.enqueue(AiMessage.from(
                toolRequest("call-1", "escalateTicket", "{\"reason\":\"服务投诉\"}")));
        chatModel.enqueue(AiMessage.from("已为您升级工单，人工客服会尽快跟进。"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-escalate-tool-" + UUID.randomUUID(), "我要投诉"));

        assertThat(response.intent()).isEqualTo(Intent.ESCALATION);
        assertThat(response.answer()).isEqualTo("已为您升级工单，人工客服会尽快跟进。");
        assertThat(response.toolsUsed()).containsExactly("escalateTicket(服务投诉)");
        Ticket ticket = ticketService.getByTicketNo(response.ticketNo());
        assertThat(ticket.getStatus()).isEqualTo(TicketStatus.ESCALATED);
        assertThat(ticket.getPriority()).isEqualTo(TicketPriority.HIGH);
        assertThat(ticket.getAssignee()).isEqualTo("human-queue");
        assertThat(response.trace())
                .filteredOn(step -> "tool_call".equals(step.action()))
                .extracting(AgentStepView::decision)
                .containsExactly("escalateTicket(服务投诉)");
        assertThat(chatModel.requests().get(0).toolSpecifications())
                .extracting(ToolSpecification::name)
                .containsExactly("escalateTicket");
    }

    @Test
    void escalationToolLoopWithoutToolCallFallsBackToDeterministicEscalation() {
        chatModel.enqueue(AiMessage.from("已为您转接人工客服。"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-escalate-fallback-" + UUID.randomUUID(), "请帮我转人工客服"));

        assertThat(response.intent()).isEqualTo(Intent.ESCALATION);
        assertThat(response.answer()).contains("已为您转接人工客服，工单号：" + response.ticketNo());
        assertThat(response.toolsUsed()).containsExactly("escalateTicket(" + response.ticketNo() + ")");
        Ticket ticket = ticketService.getByTicketNo(response.ticketNo());
        assertThat(ticket.getStatus()).isEqualTo(TicketStatus.ESCALATED);
        assertThat(ticket.getPriority()).isEqualTo(TicketPriority.HIGH);
    }

    @Test
    void refundToolLoopCannotExpandExplicitAmountToFullRefund() {
        String orderNo = createDeliveredOrder();
        chatModel.enqueue(AiMessage.from(toolRequest(
                "call-1", "checkRefundEligibility", "{\"orderNo\":\"" + orderNo + "\"}")));
        chatModel.enqueue(AiMessage.from(toolRequest(
                "call-2", "draftRefund", "{\"orderNo\":\"" + orderNo + "\",\"reason\":\"部分退款\"}")));
        chatModel.enqueue(AiMessage.from("已为您创建退款草稿，需人工审批通过后才会执行。"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-refund-explicit-amount-" + UUID.randomUUID(),
                "订单 " + orderNo + " 申请退款30元"));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isTrue();
        RefundRequest refund = refundRequestRepository.findByRefundNo(response.refundNo()).orElseThrow();
        assertThat(refund.getAmount()).isEqualByComparingTo("30.00");
        assertThat(refund.getStatus()).isEqualTo(RefundStatus.PENDING_APPROVAL);
        assertThat(refund.getOrderNo()).isEqualTo(orderNo);
    }

    @Test
    void refundToolLoopRejectsMismatchedPartialAmountAndFallsBackToUserAmount() {
        String orderNo = createDeliveredOrder();
        chatModel.enqueue(AiMessage.from(toolRequest(
                "call-1", "draftPartialRefund",
                "{\"orderNo\":\"" + orderNo + "\",\"reason\":\"部分退款\",\"amount\":50}")));
        chatModel.enqueue(AiMessage.from("已为您创建退款草稿。"));

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-refund-mismatch-" + UUID.randomUUID(),
                "订单 " + orderNo + " 申请部分退款 30 元"));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isTrue();
        RefundRequest refund = refundRequestRepository.findByRefundNo(response.refundNo()).orElseThrow();
        assertThat(refund.getAmount()).isEqualByComparingTo("30.00");
        assertThat(refund.getStatus()).isEqualTo(RefundStatus.PENDING_APPROVAL);
        assertThat(refund.getOrderNo()).isEqualTo(orderNo);
    }

    private String createDeliveredOrder() {
        String orderNo = "ORD-TL" + System.nanoTime();
        Instant now = Instant.now();
        com.support.agent.model.entity.CustomerOrder order = new com.support.agent.model.entity.CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo("CUST-001");
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("77.00"));
        order.setCurrency("CNY");
        order.setItemSummary("工具循环槽位测试商品 x1");
        order.setTrackingNo("SF-TL");
        order.setCarrier("顺丰速运");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        customerOrderRepository.save(order);
        return orderNo;
    }

    private static ToolExecutionRequest toolRequest(String id, String name, String arguments) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name(name)
                .arguments(arguments)
                .build();
    }

    private static List<ToolExecutionResultMessage> toolResults(List<dev.langchain4j.data.message.ChatMessage> messages) {
        return messages.stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .toList();
    }
}
