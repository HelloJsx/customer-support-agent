package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.enums.Intent;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class ConversationFollowUpTest {

    @Autowired
    private AgentOrchestrator orchestrator;

    @Test
    void orderFollowUpInheritsOrderNumberFromHistory() {
        String conversationId = "test-followup-order-" + UUID.randomUUID();

        ChatResponse first = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我的订单 ORD-2026002 到哪了？"));
        assertThat(first.intent()).isEqualTo(Intent.ORDER);

        ChatResponse followUp = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "那物流呢？"));

        assertThat(followUp.intent()).isEqualTo(Intent.ORDER);
        assertThat(followUp.answer()).contains("ORD-2026002");
        assertThat(followUp.toolsUsed())
                .contains("queryOrder(ORD-2026002)", "queryLogistics(ORD-2026002)");
    }

    @Test
    void refundFollowUpInheritsOrderNumberFromHistory() {
        String conversationId = "test-followup-refund-" + UUID.randomUUID();

        ChatResponse first = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"));
        assertThat(first.intent()).isEqualTo(Intent.ORDER);

        ChatResponse followUp = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "那帮我申请退款"));

        assertThat(followUp.intent()).isEqualTo(Intent.REFUND);
        assertThat(followUp.requiresApproval()).isTrue();
        assertThat(followUp.toolsUsed()).contains("draftRefund(ORD-2026001)");
    }
}
