package com.support.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.agent.loop.ScriptedToolLoopChatModel;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.MessageView;
import com.support.agent.model.dto.chat.StreamMeta;
import com.support.agent.model.enums.MessageRole;
import com.support.agent.service.TicketService;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.util.ArrayList;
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "app.refund.outbox.enabled=false",
        "app.agent.tool-loop-enabled=true",
        "app.agent.max-tool-rounds=4",
        "app.agent.parallel-agents-enabled=false",
        "app.agent.stream-timeout=5s",
        "app.agent.sse-timeout=10s"
})
@ActiveProfiles("local")
@Import(ToolLoopStreamingConsistencyTest.StubModelConfig.class)
class ToolLoopStreamingConsistencyTest {

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private ScriptedToolLoopChatModel chatModel;
    @Autowired
    private TicketService ticketService;

    @BeforeEach
    void reset() {
        chatModel.reset();
    }

    @Test
    void toolLoopSuppressesGenerationTokensAndEmitsFinalChunksConsistently() {
        chatModel.enqueue(AiMessage.from("{\"intent\":\"ORDER\",\"confidence\":0.95,\"reason\":\"test\"}"));
        chatModel.enqueue(AiMessage.from(toolRequest(
                "call-1", "queryOrder", "{\"orderNo\":\"ORD-2026001\"}")));
        chatModel.enqueue(AiMessage.from("订单 ORD-2026001 已签收，承运商顺丰速运。"));
        RecordingListener listener = new RecordingListener();
        String conversationId = "test-tool-stream-" + UUID.randomUUID();

        ChatResponse response = orchestrator.chatStreaming(new ChatRequest(
                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"), listener);

        assertThat(response.answer()).isEqualTo("订单 ORD-2026001 已签收，承运商顺丰速运。");
        assertThat(response.toolsUsed()).contains("queryOrder(ORD-2026001)");
        assertThat(String.join("", listener.tokens)).isEqualTo(response.answer());
        assertThat(listener.replaces).isEmpty();
        assertThat(listener.progress).isNotEmpty();
        assertThat(listener.progress.get(0)).contains("查询订单");
        assertThat(listener.events.indexOf("progress")).isLessThan(listener.events.indexOf("token"));
        assertThat(listener.done).isSameAs(response);
        assertThat(lastAssistantMessage(conversationId)).isEqualTo(response.answer());
    }

    private String lastAssistantMessage(String conversationId) {
        return ticketService.messages(conversationId).stream()
                .filter(message -> message.role() == MessageRole.ASSISTANT)
                .reduce((first, second) -> second)
                .map(MessageView::content)
                .orElse(null);
    }

    private static ToolExecutionRequest toolRequest(String id, String name, String arguments) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name(name)
                .arguments(arguments)
                .build();
    }

    static class RecordingListener implements ChatStreamListener {

        private final List<String> tokens = new ArrayList<>();
        private final List<String> progress = new ArrayList<>();
        private final List<String> replaces = new ArrayList<>();
        private final List<String> events = new ArrayList<>();
        private ChatResponse done;

        @Override
        public void onMeta(StreamMeta meta) {
            events.add("meta");
        }

        @Override
        public void onToken(String delta) {
            tokens.add(delta);
            events.add("token");
        }

        @Override
        public void onProgress(String message) {
            progress.add(message);
            events.add("progress");
        }

        @Override
        public void onReplace(String finalAnswer) {
            replaces.add(finalAnswer);
            events.add("replace");
        }

        @Override
        public void onDone(ChatResponse response) {
            done = response;
            events.add("done");
        }
    }

    @TestConfiguration
    static class StubModelConfig {

        @Bean
        ScriptedToolLoopChatModel scriptedToolLoopChatModel() {
            return new ScriptedToolLoopChatModel();
        }

        @Bean
        StreamingChatModel forbiddenStreamingChatModel() {
            return new StreamingChatModel() {
                @Override
                public void chat(dev.langchain4j.model.chat.request.ChatRequest request,
                                 StreamingChatResponseHandler handler) {
                    throw new AssertionError("tool-loop path must not directly stream tokens");
                }
            };
        }
    }
}
