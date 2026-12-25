package com.support.agent.agent.loop;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.agent.AgentContext;
import com.support.agent.agent.loop.ToolInvocationCollector.ToolInvocation;
import com.support.agent.common.exception.TicketTransitionException;
import com.support.agent.config.AgentProperties;
import com.support.agent.service.LlmUsageService;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolExecutor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * Minimal LangChain4j tool-calling loop: drives {@code ChatModel} with {@code ToolSpecification}s,
 * executes requested tools via {@link DefaultToolExecutor}, feeds results back and repeats until
 * the model answers in plain text. Every failure path returns {@link Optional#empty()} so callers
 * can fall back to the deterministic agent.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ToolLoopService {

    private final ObjectProvider<ChatModel> chatModelProvider;
    private final AgentProperties agentProperties;
    private final ObjectMapper objectMapper;
    private final LlmUsageService llmUsageService;

    public boolean isAvailable() {
        return chatModelProvider.getIfAvailable() != null;
    }

    public Optional<ToolLoopResult> run(String systemPrompt, AgentContext context, Object boundTools) {
        ChatModel chatModel = chatModelProvider.getIfAvailable();
        if (chatModel == null) {
            return Optional.empty();
        }

        List<ToolSpecification> specifications = ToolSpecifications.toolSpecificationsFrom(boundTools);
        Map<String, ToolExecutor> executors = buildExecutors(boundTools);
        List<ChatMessage> messages = new ArrayList<>();
        if (StringUtils.hasText(systemPrompt)) {
            messages.add(SystemMessage.from(systemPrompt));
        }
        if (context.getHistory() != null) {
            messages.addAll(context.getHistory());
        }
        messages.add(UserMessage.from(context.getUserMessage()));

        ToolInvocationCollector collector = new ToolInvocationCollector(objectMapper);
        int maxRounds = Math.max(1, agentProperties.getMaxToolRounds());
        try {
            for (int round = 0; round < maxRounds; round++) {
                ChatRequest request = ChatRequest.builder()
                        .messages(messages)
                        .toolSpecifications(specifications)
                        .build();
                ChatResponse response = chatModel.chat(request);
                if (response != null) {
                    String agentLabel = context.getIntent() == null ? "UNKNOWN" : context.getIntent().name();
                    llmUsageService.record(agentLabel, response.modelName(), response.tokenUsage());
                }
                AiMessage aiMessage = response == null ? null : response.aiMessage();
                if (aiMessage == null) {
                    return Optional.empty();
                }
                List<ToolExecutionRequest> toolRequests = aiMessage.toolExecutionRequests();
                if (toolRequests == null || toolRequests.isEmpty()) {
                    String text = aiMessage.text();
                    return StringUtils.hasText(text)
                            ? Optional.of(new ToolLoopResult(text.trim(), collector.invocations()))
                            : Optional.empty();
                }
                messages.add(aiMessage);
                List<ToolExecutionOutcome> outcomes = executeTools(executors, toolRequests);
                for (ToolExecutionOutcome outcome : outcomes) {
                    collector.record(outcome.request(), outcome.result(), outcome.latencyMs());
                    messages.add(ToolExecutionResultMessage.from(outcome.request(), outcome.result()));
                }
            }
            log.warn("Tool loop exceeded {} rounds, falling back to deterministic path", maxRounds);
            return Optional.empty();
        } catch (TicketTransitionException ex) {
            // A write-path state conflict must roll back the surrounding transaction instead of
            // being turned into a fallback answer.
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("Tool loop interrupted, falling back to deterministic path");
            return Optional.empty();
        } catch (Exception ex) {
            log.warn("Tool loop failed, falling back to deterministic path: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Runs all tool calls requested in one model turn. Multiple independent calls execute
     * concurrently on virtual threads, while results are collected and fed back to the model in
     * the original request order so transcripts stay deterministic.
     */
    private List<ToolExecutionOutcome> executeTools(Map<String, ToolExecutor> executors,
                                                    List<ToolExecutionRequest> requests)
            throws InterruptedException {
        if (requests.size() == 1) {
            return List.of(executeTimed(executors, requests.get(0)));
        }
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<ToolExecutionOutcome>> futures = new ArrayList<>(requests.size());
            for (ToolExecutionRequest request : requests) {
                futures.add(pool.submit(() -> executeTimed(executors, request)));
            }
            List<ToolExecutionOutcome> outcomes = new ArrayList<>(requests.size());
            for (Future<ToolExecutionOutcome> future : futures) {
                try {
                    outcomes.add(future.get());
                } catch (ExecutionException ex) {
                    Throwable cause = ex.getCause() == null ? ex : ex.getCause();
                    if (cause instanceof TicketTransitionException transitionException) {
                        throw transitionException;
                    }
                    throw new IllegalStateException("Parallel tool execution failed: " + cause.getMessage(), cause);
                }
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    private ToolExecutionOutcome executeTimed(Map<String, ToolExecutor> executors,
                                              ToolExecutionRequest request) {
        long started = System.currentTimeMillis();
        String result = executeTool(executors, request);
        return new ToolExecutionOutcome(request, result, System.currentTimeMillis() - started);
    }

    private String executeTool(Map<String, ToolExecutor> executors, ToolExecutionRequest request) {
        ToolExecutor executor = executors.get(request.name());
        if (executor == null) {
            return "未知工具: " + request.name();
        }
        try {
            String result = executor.execute(request, null);
            return result == null ? "" : result;
        } catch (TicketTransitionException ex) {
            throw ex;
        } catch (Exception ex) {
            // Surface the failure to the model as a tool result so it can answer politely.
            log.warn("Tool '{}' execution failed: {}", request.name(), ex.getMessage());
            return "工具执行失败: " + ex.getMessage();
        }
    }

    private Map<String, ToolExecutor> buildExecutors(Object boundTools) {
        Map<String, ToolExecutor> executors = new LinkedHashMap<>();
        for (Method method : boundTools.getClass().getMethods()) {
            if (method.isAnnotationPresent(Tool.class)) {
                executors.put(ToolSpecifications.toolNameFrom(method),
                        new DefaultToolExecutor(boundTools, method));
            }
        }
        return executors;
    }

    private record ToolExecutionOutcome(ToolExecutionRequest request, String result, long latencyMs) {
    }

    public record ToolLoopResult(String answer, List<ToolInvocation> invocations) {

        public ToolLoopResult {
            invocations = invocations == null ? List.of() : List.copyOf(invocations);
        }

        public List<String> toolsUsed() {
            return ToolInvocationCollector.formatToolsUsed(invocations);
        }
    }
}
