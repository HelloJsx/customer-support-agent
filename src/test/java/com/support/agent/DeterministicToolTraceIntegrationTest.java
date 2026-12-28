package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.model.dto.chat.AgentStepView;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.order.LogisticsView;
import com.support.agent.model.dto.order.OrderView;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.service.OrderService;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"app.refund.outbox.enabled=false", "app.agent.parallel-agents-enabled=false"})
@ActiveProfiles("local")
class DeterministicToolTraceIntegrationTest {

    @Autowired
    private AgentOrchestrator orchestrator;

    @MockitoBean
    private OrderService orderService;

    @Test
    void deterministicToolCallsRecordRealLatencyAndDraftLatencyExcludesToolTime() {
        String orderNo = "ORD-2026001";
        when(orderService.getOrderView(eq(orderNo), anyString())).thenAnswer(invocation -> {
            Thread.sleep(80);
            return new OrderView(orderNo, "CUST-001", OrderStatus.DELIVERED, new BigDecimal("399.00"),
                    "CNY", "Nimbus 智能音箱 x1", "SF1234567890", "顺丰速运",
                    Instant.now().minusSeconds(86400), Instant.now().minusSeconds(3600));
        });
        when(orderService.getLogistics(eq(orderNo), anyString())).thenAnswer(invocation -> {
            Thread.sleep(80);
            return new LogisticsView(orderNo, "顺丰速运", "SF1234567890", "DELIVERED", "包裹已签收");
        });

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", "test-deterministic-trace-" + System.nanoTime(),
                "订单 " + orderNo + " 到哪了？"));

        List<AgentStepView> toolCalls = response.trace().stream()
                .filter(step -> "tool_call".equals(step.action()))
                .toList();
        assertThat(toolCalls).hasSize(2);
        assertThat(toolCalls).allSatisfy(step -> {
            assertThat(step.latencyMs()).isGreaterThanOrEqualTo(60L);
            assertThat(step.outputSummary()).isNotBlank();
        });
        assertThat(toolCalls).extracting(AgentStepView::decision)
                .containsExactly("queryOrder(" + orderNo + ")", "queryLogistics(" + orderNo + ")");

        AgentStepView draft = response.trace().stream()
                .filter(step -> "draft_answer".equals(step.action()))
                .findFirst()
                .orElseThrow();
        assertThat(draft.latencyMs())
                .as("draft_answer latency should exclude tool execution time")
                .isLessThan(60L);
    }
}
