package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import com.support.agent.agent.AgentContext;
import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.agent.ChatStreamListener;
import com.support.agent.agent.OrderAgent;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.StreamMeta;
import com.support.agent.service.ConversationMemoryService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class ChatFailureAtomicityTest {

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private ConversationMemoryService conversationMemoryService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    private OrderAgent orderAgent;

    @Test
    void failedDispatchLeavesNoUserMessageOrMemoryEntry() {
        String conversationId = "test-chat-failure-" + UUID.randomUUID();
        doThrow(new IllegalStateException("agent boom")).when(orderAgent).handle(any(AgentContext.class));

        assertThatThrownBy(() -> orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("agent boom");

        assertThat(conversationMemoryService.history(conversationId)).isEmpty();
        assertThat(messageCount(conversationId)).isZero();
    }

    @Test
    void failedStreamingDispatchLeavesNoUserMessageOrMemoryEntry() {
        String conversationId = "test-stream-failure-" + UUID.randomUUID();
        doThrow(new IllegalStateException("agent boom")).when(orderAgent).handle(any(AgentContext.class));

        assertThatThrownBy(() -> orchestrator.chatStreaming(new ChatRequest(
                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"), noopListener()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("agent boom");

        assertThat(conversationMemoryService.history(conversationId)).isEmpty();
        assertThat(messageCount(conversationId)).isZero();
    }

    private int messageCount(String conversationId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ticket_messages WHERE conversation_id = ?",
                Integer.class, conversationId);
        return count == null ? 0 : count;
    }

    private ChatStreamListener noopListener() {
        return new ChatStreamListener() {
            @Override
            public void onMeta(StreamMeta meta) {
            }

            @Override
            public void onToken(String delta) {
            }

            @Override
            public void onDone(ChatResponse response) {
            }
        };
    }
}
