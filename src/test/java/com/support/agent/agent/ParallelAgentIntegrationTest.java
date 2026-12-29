package com.support.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.model.dto.chat.AgentStepView;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.enums.AgentType;
import com.support.agent.model.enums.Intent;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class ParallelAgentIntegrationTest {

    @Autowired
    private AgentOrchestrator orchestrator;

    @Test
    void mixedOrderAndPolicyQuestionRunsReadOnlyAgentsInParallelAndMergesResponse() {
        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001",
                "test-parallel-" + UUID.randomUUID(),
                "订单 ORD-2026001 到哪了？退货政策是什么？"));

        assertThat(response.intent()).isEqualTo(Intent.ORDER);
        assertThat(response.routingReason()).contains("parallel=KNOWLEDGE");
        assertThat(response.answer())
                .contains("订单 ORD-2026001 当前状态：已签收")
                .contains("根据知识库资料")
                .contains("参考资料");
        assertThat(response.citations()).isNotEmpty();
        assertThat(response.toolsUsed())
                .contains("queryOrder(ORD-2026001)", "queryLogistics(ORD-2026001)", "knowledgeSearch");
        assertThat(response.requiresApproval()).isFalse();
        assertThat(response.handledByHuman()).isFalse();

        assertThat(response.trace())
                .filteredOn(step -> "parallel_agent".equals(step.action()))
                .extracting(AgentStepView::agent, AgentStepView::decision)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(AgentType.ORDER, "completed"),
                        org.assertj.core.groups.Tuple.tuple(AgentType.KNOWLEDGE, "completed"));
        assertThat(response.trace())
                .filteredOn(step -> "tool_call".equals(step.action()))
                .extracting(AgentStepView::decision)
                .contains("queryOrder(ORD-2026001)", "queryLogistics(ORD-2026001)", "knowledgeSearch");
    }

    @Test
    void parallelKnowledgeMissDoesNotAppendApologyOrTransferNotice() {
        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001",
                "test-parallel-miss-" + UUID.randomUUID(),
                "ORD-2026001 到哪了？火星种植如何实现是否可行？"));

        assertThat(response.intent()).isEqualTo(Intent.ORDER);
        assertThat(response.routingReason()).contains("parallel=KNOWLEDGE");
        assertThat(response.answer())
                .contains("订单 ORD-2026001 当前状态：已签收")
                .doesNotContain("抱歉")
                .doesNotContain("知识库暂无")
                .doesNotContain("转人工");
        assertThat(response.citations()).isEmpty();
        assertThat(response.toolsUsed()).contains("queryOrder(ORD-2026001)", "knowledgeSearch");
    }
}
