package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.AiProperties;
import com.support.agent.config.PromptLoader;
import com.support.agent.model.entity.LlmUsage;
import com.support.agent.repository.LlmUsageRepository;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.tracing.test.simple.SimpleSpan;
import io.micrometer.tracing.test.simple.SimpleTracer;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

@SuppressWarnings("unchecked")
class LlmClientTracingTest {

    @Test
    void completeCreatesSpanAndRecordsPromptVersionAndLatency() {
        ScriptedChat chat = new ScriptedChat();
        chat.next = ChatResponse.builder()
                .aiMessage(AiMessage.from("您好"))
                .tokenUsage(new TokenUsage(10, 5, 15))
                .modelName("test-model")
                .build();
        SimpleTracer tracer = new SimpleTracer();
        LlmUsageRepository repository = mock(LlmUsageRepository.class);
        when(repository.save(any(LlmUsage.class))).thenAnswer(invocation -> invocation.getArgument(0));
        LlmUsageService usage = new LlmUsageService(repository, new AiProperties());
        PromptLoader promptLoader = new PromptLoader();
        ObjectProvider<ChatModel> chatProvider = mock(ObjectProvider.class);
        when(chatProvider.getIfAvailable()).thenReturn(chat);
        ObjectProvider<StreamingChatModel> streamProvider = mock(ObjectProvider.class);
        LlmClient client = new LlmClient(chatProvider, streamProvider, usage, new AiProperties(),
                promptLoader, new TraceSpans(tracer));

        usage.begin();
        Optional<String> result = client.complete("ORDER", "system", "hi");
        usage.flush(null, "conv-trace");
        usage.clear();

        assertThat(result).contains("您好");
        List<SimpleSpan> spans = tracer.getSpans().stream().toList();
        assertThat(spans).anySatisfy(span -> {
            assertThat(span.getName()).isEqualTo("llm.complete");
            assertThat(span.getTags())
                    .containsEntry("llm.agent", "ORDER")
                    .containsEntry("llm.status", "ok")
                    .containsEntry("llm.model", "test-model")
                    .containsEntry("llm.prompt.version", promptLoader.version())
                    .containsEntry("llm.input_tokens", "10")
                    .containsEntry("llm.output_tokens", "5");
        });

        ArgumentCaptor<LlmUsage> captor = ArgumentCaptor.forClass(LlmUsage.class);
        verify(repository).save(captor.capture());
        LlmUsage saved = captor.getValue();
        assertThat(saved.getPromptVersion()).isEqualTo(promptLoader.version());
        assertThat(saved.getLatencyMs()).isGreaterThanOrEqualTo(0L);
        assertThat(saved.getModel()).isEqualTo("test-model");
    }

    @Test
    void streamCreatesSpanAndRecordsPromptVersionAndLatency() {
        StreamingChatModel streaming = mock(StreamingChatModel.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            StreamingChatResponseHandler handler = invocation.getArgument(1);
            handler.onPartialResponse("您");
            handler.onPartialResponse("好");
            handler.onCompleteResponse(ChatResponse.builder()
                    .aiMessage(AiMessage.from("您好"))
                    .tokenUsage(new TokenUsage(4, 2, 6))
                    .modelName("stream-model")
                    .build());
            return null;
        }).when(streaming).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        SimpleTracer tracer = new SimpleTracer();
        LlmUsageRepository repository = mock(LlmUsageRepository.class);
        when(repository.save(any(LlmUsage.class))).thenAnswer(invocation -> invocation.getArgument(0));
        LlmUsageService usage = new LlmUsageService(repository, new AiProperties());
        PromptLoader promptLoader = new PromptLoader();
        ObjectProvider<ChatModel> chatProvider = mock(ObjectProvider.class);
        ObjectProvider<StreamingChatModel> streamProvider = mock(ObjectProvider.class);
        when(streamProvider.getIfAvailable()).thenReturn(streaming);
        LlmClient client = new LlmClient(chatProvider, streamProvider, usage, new AiProperties(),
                promptLoader, new TraceSpans(tracer));

        usage.begin();
        StringBuilder streamed = new StringBuilder();
        Optional<String> result = client.completeStreaming("KNOWLEDGE", "system",
                List.of(), streamed::append);
        usage.flush(null, "conv-stream-trace");
        usage.clear();

        assertThat(result).contains("您好");
        assertThat(streamed.toString()).isEqualTo("您好");
        assertThat(tracer.getSpans()).anySatisfy(span -> {
            assertThat(span.getName()).isEqualTo("llm.stream");
            assertThat(span.getTags())
                    .containsEntry("llm.agent", "KNOWLEDGE")
                    .containsEntry("llm.status", "ok")
                    .containsEntry("llm.streaming", "true")
                    .containsEntry("llm.prompt.version", promptLoader.version());
        });
        ArgumentCaptor<LlmUsage> captor = ArgumentCaptor.forClass(LlmUsage.class);
        verify(repository).save(captor.capture());
        assertThat(captor.getValue().getPromptVersion()).isEqualTo(promptLoader.version());
        assertThat(captor.getValue().getLatencyMs()).isGreaterThanOrEqualTo(0L);
        assertThat(captor.getValue().getModel()).isEqualTo("stream-model");
    }

    static class ScriptedChat implements ChatModel {

        ChatResponse next;

        @Override
        public ChatResponse chat(ChatRequest request) {
            return next;
        }
    }
}
