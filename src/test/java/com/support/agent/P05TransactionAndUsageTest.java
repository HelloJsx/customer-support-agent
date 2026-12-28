package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.entity.LlmUsage;
import com.support.agent.repository.LlmUsageRepository;
import com.support.agent.service.LlmUsageService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.output.TokenUsage;
import java.util.ArrayDeque;
import java.util.Deque;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
@Import(P05TransactionAndUsageTest.StubModelConfig.class)
class P05TransactionAndUsageTest {

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private ProbingChatModel chatModel;
    @Autowired
    private LlmUsageService llmUsageService;
    @Autowired
    private LlmUsageRepository llmUsageRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void reset() {
        chatModel.reset();
    }

    @Test
    void nonStreamingLlmCallRunsOutsideDatabaseTransaction() {
        chatModel.enqueue(new ScriptedResponse(
                "{\"intent\":\"ORDER\",\"confidence\":0.95,\"reason\":\"test\"}",
                new TokenUsage(10, 5, 15)));
        chatModel.enqueue(new ScriptedResponse(
                "订单 ORD-2026001 当前状态：已签收。",
                new TokenUsage(20, 10, 30)));
        String conversationId = "test-p05-tx-" + UUID.randomUUID();

        ChatResponse response = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"));

        assertThat(response.answer()).contains("ORD-2026001");
        assertThat(chatModel.sawActiveTransaction)
                .as("LLM calls must not run inside a DB transaction")
                .isFalse();
        List<LlmUsage> rows = llmUsageRepository.findByConversationIdOrderByCreatedAtAsc(conversationId);
        assertThat(rows).hasSize(2);
        assertThat(rows.stream().mapToInt(LlmUsage::getTotalTokens).sum()).isEqualTo(45);
    }

    @Test
    void usageFlushUsesRequiresNewSoBusinessRollbackKeepsCostRecord() {
        String conversationId = "test-p05-usage-" + UUID.randomUUID();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        tx.executeWithoutResult(status -> {
            llmUsageService.begin();
            llmUsageService.record("ORDER", "test-model", new TokenUsage(100, 20, 120));
            status.setRollbackOnly();
            llmUsageService.flush(null, conversationId);
            llmUsageService.clear();
        });

        List<LlmUsage> rows = llmUsageRepository.findByConversationIdOrderByCreatedAtAsc(conversationId);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getInputTokens()).isEqualTo(100);
        assertThat(rows.get(0).getOutputTokens()).isEqualTo(20);
    }

    @TestConfiguration
    static class StubModelConfig {

        @Bean
        ProbingChatModel probingChatModel() {
            return new ProbingChatModel();
        }
    }

    record ScriptedResponse(String text, TokenUsage usage) {
    }

    static class ProbingChatModel implements ChatModel {

        private final Deque<ScriptedResponse> script = new ArrayDeque<>();
        private boolean sawActiveTransaction;

        void reset() {
            script.clear();
            sawActiveTransaction = false;
        }

        void enqueue(ScriptedResponse response) {
            script.add(response);
        }

        @Override
        public dev.langchain4j.model.chat.response.ChatResponse chat(
                dev.langchain4j.model.chat.request.ChatRequest request) {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                sawActiveTransaction = true;
            }
            ScriptedResponse next = script.poll();
            if (next == null) {
                throw new IllegalStateException("No scripted response left");
            }
            return dev.langchain4j.model.chat.response.ChatResponse.builder()
                    .aiMessage(AiMessage.from(next.text()))
                    .tokenUsage(next.usage())
                    .build();
        }
    }
}
