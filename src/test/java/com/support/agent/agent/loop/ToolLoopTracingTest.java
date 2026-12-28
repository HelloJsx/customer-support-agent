package com.support.agent.agent.loop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.agent.AgentContext;
import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.AgentProperties;
import com.support.agent.config.AiProperties;
import com.support.agent.config.PromptLoader;
import com.support.agent.model.enums.Intent;
import com.support.agent.repository.LlmUsageRepository;
import com.support.agent.service.LlmUsageService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.tracing.test.simple.SimpleSpan;
import io.micrometer.tracing.test.simple.SimpleTracer;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

@SuppressWarnings("unchecked")
class ToolLoopTracingTest {

    @Test
    void toolLoopCreatesLlmAndToolSpans() {
        ScriptedToolLoopChatModel chatModel = new ScriptedToolLoopChatModel();
        chatModel.enqueue(AiMessage.from(List.of(
                ToolExecutionRequest.builder()
                        .id("call-1")
                        .name("echo")
                        .arguments("{\"v\":\"x\"}")
                        .build())),
                new TokenUsage(12, 4, 16));
        chatModel.enqueue(AiMessage.from("done"), new TokenUsage(8, 3, 11));
        ObjectProvider<ChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(chatModel);
        LlmUsageRepository repository = mock(LlmUsageRepository.class);
        LlmUsageService usage = new LlmUsageService(repository, new AiProperties());
        SimpleTracer tracer = new SimpleTracer();
        PromptLoader promptLoader = new PromptLoader();
        ToolLoopService service = new ToolLoopService(provider, new AgentProperties(),
                new ObjectMapper(), usage, promptLoader, new TraceSpans(tracer));
        AgentContext context = AgentContext.builder()
                .userMessage("run echo")
                .intent(Intent.ORDER)
                .build();

        var result = service.run("system", context, new EchoTools());

        assertThat(result).isPresent();
        List<SimpleSpan> llmSpans = tracer.getSpans().stream()
                .filter(span -> "llm.tool_loop".equals(span.getName()))
                .toList();
        assertThat(llmSpans).hasSize(2);
        assertThat(llmSpans).allSatisfy(span -> assertThat(span.getTags())
                .containsEntry("llm.agent", "ORDER")
                .containsEntry("llm.prompt.version", promptLoader.version())
                .containsEntry("llm.status", "ok"));
        assertThat(tracer.getSpans()).anySatisfy(span -> {
            assertThat(span.getName()).isEqualTo("tool.execute");
            assertThat(span.getTags())
                    .containsEntry("tool.name", "echo")
                    .containsEntry("tool.status", "ok");
        });
    }

    public static class EchoTools {

        @Tool(name = "echo", value = "echo the value")
        public String echo(@P("value") String value) {
            return "echo:" + value;
        }
    }
}
