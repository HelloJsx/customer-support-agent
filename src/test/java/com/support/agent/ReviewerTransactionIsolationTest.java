package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

import com.support.agent.agent.AgentContext;
import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.agent.OrderAgent;
import com.support.agent.agent.ReviewerAgent;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.enums.AgentType;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.RefundRequestRepository;
import com.support.agent.service.ConversationMemoryService;
import com.support.agent.service.TicketService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class ReviewerTransactionIsolationTest {

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private TicketService ticketService;
    @Autowired
    private ConversationMemoryService conversationMemoryService;
    @Autowired
    private CustomerOrderRepository orderRepository;
    @Autowired
    private RefundRequestRepository refundRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    private ReviewerAgent reviewerAgent;
    @MockitoSpyBean
    private OrderAgent orderAgent;
    @MockitoSpyBean
    private ConversationMemoryService conversationMemoryServiceSpy;

    @Test
    void reviewerRevisionAndGuardRunOutsideDatabaseTransaction() {
        AtomicBoolean reviseSawTransaction = new AtomicBoolean(true);
        AtomicBoolean reviewSawTransaction = new AtomicBoolean(true);
        doReturn(com.support.agent.agent.AgentResponse.builder()
                .agent(AgentType.ORDER)
                .content("已退款，请查收。")
                .toolsUsed(java.util.List.of("queryOrder(ORD-X)"))
                .build()).when(orderAgent).handle(any(AgentContext.class));
        doReturn(true).when(reviewerAgent).canRevise();
        doAnswer(invocation -> {
            reviseSawTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            return Optional.of("退款申请尚未执行，需人工审批通过后才会处理。");
        }).when(reviewerAgent).revise(any(AgentContext.class), any(), anyString());
        doAnswer(invocation -> {
            reviewSawTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            return invocation.callRealMethod();
        }).when(reviewerAgent).review(any(AgentContext.class), any());

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-review-tx-" + UUID.randomUUID(), "订单 ORD-2026001 到哪了？"));

        assertThat(reviseSawTransaction).isFalse();
        assertThat(reviewSawTransaction).isFalse();
        assertThat(response.answer()).isEqualTo("退款申请尚未执行，需人工审批通过后才会处理。");
        assertThat(ticketService.messages(response.conversationId()))
                .filteredOn(message -> message.role() == com.support.agent.model.enums.MessageRole.ASSISTANT)
                .extracting(com.support.agent.model.dto.chat.MessageView::content)
                .containsExactly("退款申请尚未执行，需人工审批通过后才会处理。");
        var trace = ticketService.detail(response.ticketNo()).traces();
        assertThat(trace).extracting(com.support.agent.model.dto.chat.AgentStepView::action)
                .contains("review_revision", "review_answer");
    }

    @Test
    void failedPostCommitMemoryUpdateRebuildsFromPersistedMessages() {
        String conversationId = "test-memory-rebuild-" + UUID.randomUUID();
        String message = "订单 ORD-2026001 到哪了？";
        doThrow(new IllegalStateException("memory store down"))
                .doCallRealMethod()
                .when(conversationMemoryServiceSpy).addTurn(eq(conversationId), anyString(), anyString());

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, message));

        assertThat(response.answer()).contains("ORD-2026001");
        assertThat(ticketService.messages(conversationId)).hasSize(2);
        var memory = conversationMemoryService.history(conversationId);
        assertThat(memory).hasSize(2);
        assertThat(memory.get(0).toString()).contains(message);
        assertThat(memory.get(1).toString()).contains("ORD-2026001");
    }

    @Test
    void sensitiveRefundFactsChangedBeforeCommitUseConservativeWording() {
        String orderNo = createDeliveredOrder();
        doAnswer(invocation -> {
            com.support.agent.agent.AgentResponse reviewed =
                    (com.support.agent.agent.AgentResponse) invocation.callRealMethod();
            if (reviewed.guardrailFacts().refundDraftCreated()
                    && reviewed.refundNo() != null) {
                jdbcTemplate.update("UPDATE refund_requests SET status = ? WHERE refund_no = ?",
                        "APPROVED", reviewed.refundNo());
            }
            return reviewed;
        }).when(reviewerAgent).review(any(AgentContext.class), any());

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-refund-recheck-" + UUID.randomUUID(),
                "我要退款，订单 " + orderNo));

        assertThat(response.intent()).isEqualTo(Intent.REFUND);
        assertThat(response.requiresApproval()).isFalse();
        assertThat(response.answer()).contains("状态已更新").doesNotContain("已退款");
        assertThat(refundRepository.findByRefundNo(response.refundNo()).orElseThrow().getStatus().name())
                .isEqualTo("APPROVED");
    }

    private String createDeliveredOrder() {
        String orderNo = "ORD-RT" + System.nanoTime();
        Instant now = Instant.now();
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo("CUST-001");
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("66.00"));
        order.setCurrency("CNY");
        order.setItemSummary("复核事务测试商品 x1");
        order.setTrackingNo("SF-RT");
        order.setCarrier("顺丰速运");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        orderRepository.save(order);
        return orderNo;
    }
}
