package com.support.agent.agent.loop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.agent.AgentContext;
import com.support.agent.agent.loop.ToolLoopService.ToolLoopResult;
import com.support.agent.config.AgentProperties;
import com.support.agent.model.enums.Intent;
import com.support.agent.service.LlmUsageService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;

class ToolLoopParallelToolExecutionTest {

    @Test
    void multipleToolRequestsInOneRoundExecuteConcurrentlyAndKeepRequestOrder() {
        ScriptedToolLoopChatModel chatModel = new ScriptedToolLoopChatModel();
        chatModel.enqueue(AiMessage.from(List.of(
                toolRequest("call-1", "first", "{\"v\":\"a\"}"),
                toolRequest("call-2", "second", "{\"v\":\"b\"}"))));
        chatModel.enqueue(AiMessage.from("done"));

        ToolLoopService service = newService(chatModel);
        BlockingTools tools = new BlockingTools(new CyclicBarrier(2));
        AgentContext context = AgentContext.builder()
                .userMessage("check both")
                .intent(Intent.ORDER)
                .history(List.of())
                .build();

        long started = System.nanoTime();
        Optional<ToolLoopResult> result = service.run("system", context, tools);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(result).isPresent();
        assertThat(result.get().answer()).isEqualTo("done");
        assertThat(result.get().toolsUsed()).containsExactly("first(a)", "second(b)");
        assertThat(elapsedMs).isLessThan(1800L);

        List<ToolExecutionResultMessage> toolResults = chatModel.requests().get(1).messages().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .toList();
        assertThat(toolResults).hasSize(2);
        assertThat(toolResults.get(0).text()).contains("first:a").doesNotContain("second:b");
        assertThat(toolResults.get(1).text()).contains("second:b").doesNotContain("first:a");
    }

    @Test
    void historyAlreadyContainingCurrentUserMessageIsNotDuplicatedInPrompt() {
        ScriptedToolLoopChatModel chatModel = new ScriptedToolLoopChatModel();
        chatModel.enqueue(AiMessage.from("done"));
        ToolLoopService service = newService(chatModel);
        AgentContext context = AgentContext.builder()
                .userMessage("check both")
                .intent(Intent.ORDER)
                .history(List.of(UserMessage.from("check both")))
                .build();

        Optional<ToolLoopResult> result = service.run("system", context, new BlockingTools(new CyclicBarrier(1)));

        assertThat(result).isPresent();
        assertThat(chatModel.requests().get(0).messages())
                .filteredOn(UserMessage.class::isInstance)
                .hasSize(1);
    }

    @Test
    void parallelToolExecutionPropagatesMdcTraceId() {
        ScriptedToolLoopChatModel chatModel = new ScriptedToolLoopChatModel();
        chatModel.enqueue(AiMessage.from(List.of(
                toolRequest("call-1", "first", "{\"v\":\"a\"}"),
                toolRequest("call-2", "second", "{\"v\":\"b\"}"))));
        chatModel.enqueue(AiMessage.from("done"));
        ToolLoopService service = newService(chatModel);
        ReportingTools tools = new ReportingTools();
        AgentContext context = AgentContext.builder()
                .userMessage("check both")
                .intent(Intent.ORDER)
                .history(List.of())
                .build();

        MDC.put("traceId", "tool-trace-42");
        try {
            Optional<ToolLoopResult> result = service.run("system", context, tools);
            assertThat(result).isPresent();
        } finally {
            MDC.clear();
        }

        assertThat(tools.traceIds).containsOnly("tool-trace-42");
    }

    @SuppressWarnings("unchecked")
    private static ToolLoopService newService(ScriptedToolLoopChatModel chatModel) {
        ObjectProvider<ChatModel> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(chatModel);
        AgentProperties properties = new AgentProperties();
        properties.setMaxToolRounds(2);
        LlmUsageService usage = new LlmUsageService(
                mock(com.support.agent.repository.LlmUsageRepository.class),
                new com.support.agent.config.AiProperties());
        return new ToolLoopService(provider, properties, new ObjectMapper(), usage);
    }

    private static ToolExecutionRequest toolRequest(String id, String name, String arguments) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name(name)
                .arguments(arguments)
                .build();
    }

    public static class BlockingTools {

        private final CyclicBarrier barrier;

        public BlockingTools(CyclicBarrier barrier) {
            this.barrier = barrier;
        }

        @Tool(name = "first", value = "first blocking tool")
        public String first(@P("value") String v) throws Exception {
            barrier.await(2, TimeUnit.SECONDS);
            return "first:" + v;
        }

        @Tool(name = "second", value = "second blocking tool")
        public String second(@P("value") String v) throws Exception {
            barrier.await(2, TimeUnit.SECONDS);
            return "second:" + v;
        }
    }

    public static class ReportingTools {

        private final Set<String> traceIds = ConcurrentHashMap.newKeySet();

        @Tool(name = "first", value = "first tool")
        public String first(@P("value") String v) {
            traceIds.add(String.valueOf(MDC.get("traceId")));
            return "first:" + v;
        }

        @Tool(name = "second", value = "second tool")
        public String second(@P("value") String v) {
            traceIds.add(String.valueOf(MDC.get("traceId")));
            return "second:" + v;
        }
    }
}
