package com.support.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.agent.loop.ScriptedToolLoopChatModel;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.MessageView;
import com.support.agent.model.dto.chat.StreamMeta;
import com.support.agent.model.enums.MessageRole;
import com.support.agent.service.TicketService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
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
        "app.ai.timeout=1s",
        "app.agent.tool-loop-enabled=false",
        "app.agent.parallel-agents-enabled=false",
        "app.agent.stream-timeout=5s",
        "app.agent.sse-timeout=10s"
})
@ActiveProfiles("local")
@Import(StreamingConsistencyTest.StubModelConfig.class)
class StreamingConsistencyTest {

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private ScriptedStreamingChatModel streamingModel;
    @Autowired
    private ScriptedToolLoopChatModel chatModel;
    @Autowired
    private TicketService ticketService;

    @BeforeEach
    void reset() {
        streamingModel.reset();
        chatModel.reset();
    }

    @Test
    void streamTimeoutAfterPartialTokensKeepsClientAndPersistedAnswerConsistent() {
        chatModel.enqueue(AiMessage.from("{\"intent\":\"ORDER\",\"confidence\":0.95,\"reason\":\"test\"}"));
        streamingModel.enqueuePartialThenHang("订单 ORD-2026001 正在查询");
        RecordingListener listener = new RecordingListener();
        String conversationId = "test-stream-timeout-" + UUID.randomUUID();

        ChatResponse response = orchestrator.chatStreaming(new ChatRequest(
                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"), listener);

        assertThat(response.answer())
                .contains("订单 ORD-2026001 正在查询")
                .contains("回复生成中断");
        assertThat(String.join("", listener.tokens)).isEqualTo(response.answer());
        assertThat(listener.replaces).isEmpty();
        assertThat(listener.done).isSameAs(response);
        assertThat(lastAssistantMessage(conversationId)).isEqualTo(response.answer());
    }

    @Test
    void reviewerRewriteOfDirectStreamEmitsReplaceAndMatchesPersistedContent() {
        chatModel.enqueue(AiMessage.from("{\"intent\":\"ORDER\",\"confidence\":0.95,\"reason\":\"test\"}"));
        streamingModel.enqueueTokens("订单 ORD-2026001 已退款成功。");
        chatModel.enqueue(AiMessage.from("订单 ORD-2026001 当前状态为已签收，退款需人工审批处理。"));
        RecordingListener listener = new RecordingListener();
        String conversationId = "test-stream-replace-" + UUID.randomUUID();

        ChatResponse response = orchestrator.chatStreaming(new ChatRequest(
                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"), listener);

        assertThat(String.join("", listener.tokens)).isEqualTo("订单 ORD-2026001 已退款成功。");
        assertThat(listener.replaces).containsExactly(response.answer());
        assertThat(response.answer())
                .contains("需人工审批")
                .doesNotContain("已退款成功");
        assertThat(listener.done).isSameAs(response);
        assertThat(lastAssistantMessage(conversationId)).isEqualTo(response.answer());
        assertThat(response.trace())
                .filteredOn(step -> "review_answer".equals(step.action()))
                .hasSize(1)
                .allSatisfy(step -> {
                    assertThat(step.inputSummary()).isEqualTo(response.answer());
                    assertThat(step.outputSummary()).isEqualTo(response.answer());
                });
    }

    @Test
    void directStreamWithoutRewriteNeedsNoReplaceEvent() {
        chatModel.enqueue(AiMessage.from("{\"intent\":\"ORDER\",\"confidence\":0.95,\"reason\":\"test\"}"));
        streamingModel.enqueueTokens("订单 ORD-2026001 ", "当前状态：已签收。");
        RecordingListener listener = new RecordingListener();
        String conversationId = "test-stream-ok-" + UUID.randomUUID();

        ChatResponse response = orchestrator.chatStreaming(new ChatRequest(
                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"), listener);

        assertThat(String.join("", listener.tokens)).isEqualTo(response.answer());
        assertThat(listener.replaces).isEmpty();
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

    static class RecordingListener implements ChatStreamListener {

        private final List<String> tokens = new ArrayList<>();
        private final List<String> progress = new ArrayList<>();
        private final List<String> replaces = new ArrayList<>();
        private final List<String> events = new ArrayList<>();
        private StreamMeta meta;
        private ChatResponse done;

        @Override
        public void onMeta(StreamMeta meta) {
            this.meta = meta;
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
        ScriptedStreamingChatModel scriptedStreamingChatModel() {
            return new ScriptedStreamingChatModel();
        }
    }

    static class ScriptedStreamingChatModel implements StreamingChatModel {

        private final Deque<Consumer<StreamingChatResponseHandler>> script = new ArrayDeque<>();

        void reset() {
            script.clear();
        }

        void enqueueTokens(String... tokens) {
            script.add(handler -> {
                for (String token : tokens) {
                    handler.onPartialResponse(token);
                }
                handler.onCompleteResponse(dev.langchain4j.model.chat.response.ChatResponse.builder()
                        .aiMessage(AiMessage.from(String.join("", tokens)))
                        .build());
            });
        }

        void enqueuePartialThenHang(String partial) {
            script.add(handler -> handler.onPartialResponse(partial));
        }

        @Override
        public void chat(dev.langchain4j.model.chat.request.ChatRequest request,
                         StreamingChatResponseHandler handler) {
            Consumer<StreamingChatResponseHandler> next = script.poll();
            if (next == null) {
                throw new IllegalStateException("No scripted streaming response left");
            }
            next.accept(handler);
        }
    }
}
