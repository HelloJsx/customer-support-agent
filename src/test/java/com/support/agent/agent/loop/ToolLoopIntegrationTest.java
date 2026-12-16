package com.support.agent.agent.loop;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.model.dto.chat.AgentStepView;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.enums.Intent;
import com.support.agent.service.LlmClient;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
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
        properties = {"app.agent.tool-loop-enabled=true", "app.agent.max-tool-rounds=4"})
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

        assertThat(chatModel.requests()).hasSize(2);
        assertThat(chatModel.requests().get(0).toolSpecifications())
                .extracting(ToolSpecification::name)
                .containsExactlyInAnyOrder("queryOrder", "queryLogistics", "listCustomerOrders");
        List<ToolExecutionResultMessage> toolResults = toolResults(chatModel.requests().get(1).messages());
        assertThat(toolResults).hasSize(2);
        assertThat(toolResults.get(0).text()).contains("ORD-2026001");
        assertThat(toolResults.get(1).text()).contains("顺丰速运");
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
    void exceedingMaxToolRoundsFallsBackToDeterministicAnswer() {
        for (int i = 0; i < 4; i++) {
            chatModel.enqueue(AiMessage.from(
                    toolRequest("call-" + i, "queryOrder", "{\"orderNo\":\"ORD-2026001\"}")));
        }

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-tool-loop-" + UUID.randomUUID(), "订单 ORD-2026001 到哪了"));

        assertThat(chatModel.requests()).hasSize(4);
        assertThat(response.answer()).contains("订单 ORD-2026001 当前状态：已签收");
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
