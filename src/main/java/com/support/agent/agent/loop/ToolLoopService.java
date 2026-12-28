package com.support.agent.agent.loop;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.agent.AgentContext;
import com.support.agent.agent.loop.ToolInvocationCollector.ToolInvocation;
import com.support.agent.common.async.AsyncContextPropagation;
import com.support.agent.common.exception.TicketTransitionException;
import com.support.agent.common.observability.TraceSpans;
import com.support.agent.common.util.UntrustedData;
import com.support.agent.config.AgentProperties;
import com.support.agent.config.PromptLoader;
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
import dev.langchain4j.exception.ToolExecutionException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolExecutor;
import jakarta.annotation.PreDestroy;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * Minimal LangChain4j tool-calling loop: drives {@code ChatModel} with {@code ToolSpecification}s,
 * executes requested tools via {@link DefaultToolExecutor}, feeds results back and repeats until
 * the model answers in plain text. Every failure path returns {@link Optional#empty()} so callers
 * can fall back to the deterministic agent. Tool calls run on a shared context-propagating virtual
 * thread executor with per-tool timeout, per-request call budget and explicit untrusted-data
 * wrapping.
 */
@Slf4j
@Service
public class ToolLoopService {

    private static final String UNAVAILABLE_MESSAGE = "工具暂时不可用，请稍后再试";
    private static final String TIMEOUT_MESSAGE = "工具执行超时，请稍后再试";

    private final ObjectProvider<ChatModel> chatModelProvider;
    private final AgentProperties agentProperties;
    private final ObjectMapper objectMapper;
    private final LlmUsageService llmUsageService;
    private final PromptLoader promptLoader;
    private final TraceSpans traceSpans;
    private final ExecutorService toolExecutor = AsyncContextPropagation.newVirtualThreadExecutor();

    @Autowired
    public ToolLoopService(ObjectProvider<ChatModel> chatModelProvider, AgentProperties agentProperties,
                           ObjectMapper objectMapper, LlmUsageService llmUsageService,
                           PromptLoader promptLoader, TraceSpans traceSpans) {
        this.chatModelProvider = chatModelProvider;
        this.agentProperties = agentProperties;
        this.objectMapper = objectMapper;
        this.llmUsageService = llmUsageService;
        this.promptLoader = promptLoader;
        this.traceSpans = traceSpans;
    }

    /** Convenience constructor for tests and direct instantiation (tracing disabled). */
    public ToolLoopService(ObjectProvider<ChatModel> chatModelProvider, AgentProperties agentProperties,
                           ObjectMapper objectMapper, LlmUsageService llmUsageService) {
        this(chatModelProvider, agentProperties, objectMapper, llmUsageService,
                new PromptLoader(), TraceSpans.noop());
    }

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
        // Conversation memory history convention already ends with the current user message.
        // Only append it when a caller provides history without it (e.g. direct unit usage).
        boolean historyHasCurrentUser = !messages.isEmpty()
                && messages.get(messages.size() - 1) instanceof UserMessage;
        if (!historyHasCurrentUser && StringUtils.hasText(context.getUserMessage())) {
            messages.add(UserMessage.from(context.getUserMessage()));
        }

        ToolInvocationCollector collector = new ToolInvocationCollector(objectMapper, context.getIntent());
        int maxRounds = Math.max(1, agentProperties.getMaxToolRounds());
        int maxToolCalls = Math.max(1, agentProperties.getMaxToolCalls());
        int executedToolCalls = 0;
        String memoryId = memoryId(context);
        try {
            for (int round = 0; round < maxRounds; round++) {
                ChatRequest request = ChatRequest.builder()
                        .messages(messages)
                        .toolSpecifications(specifications)
                        .build();
                ChatResponse response = chatLlm(chatModel, request, context, round);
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
                if (executedToolCalls + toolRequests.size() > maxToolCalls) {
                    log.warn("Tool loop exceeded max tool calls {} (requested {} more), falling back",
                            maxToolCalls, toolRequests.size());
                    return Optional.empty();
                }
                executedToolCalls += toolRequests.size();
                messages.add(aiMessage);
                List<ToolExecutionOutcome> outcomes = executeTools(executors, toolRequests, memoryId);
                for (ToolExecutionOutcome outcome : outcomes) {
                    collector.record(outcome.request(), outcome.result(), outcome.latencyMs());
                    messages.add(ToolExecutionResultMessage.from(
                            outcome.request(), UntrustedData.wrap(outcome.result())));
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
        } finally {
            // Preserve already executed tool invocations for audit traces even on fallback.
            context.captureToolInvocations(collector.invocations());
        }
    }

    private ChatResponse chatLlm(ChatModel chatModel, ChatRequest request, AgentContext context, int round) {
        String agent = context.getIntent() == null ? "UNKNOWN" : context.getIntent().name();
        String promptVersion = promptVersion();
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("llm.agent", agent);
        tags.put("llm.prompt.version", promptVersion);
        tags.put("llm.tool.round", Integer.toString(round + 1));
        long startedNanos = System.nanoTime();
        return traceSpans.observe("llm.tool_loop", tags, () -> {
            try {
                ChatResponse response = chatModel.chat(request);
                long latencyMs = Math.max(0L,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
                traceSpans.tagCurrent("llm.latency_ms", latencyMs);
                if (response != null) {
                    llmUsageService.record(agent, response.modelName(), response.tokenUsage(),
                            promptVersion, latencyMs);
                    traceSpans.tagCurrent("llm.model",
                            response.modelName() == null ? "unknown" : response.modelName());
                    if (response.tokenUsage() != null) {
                        traceSpans.tagCurrent("llm.input_tokens",
                                response.tokenUsage().inputTokenCount() == null
                                        ? 0 : response.tokenUsage().inputTokenCount());
                        traceSpans.tagCurrent("llm.output_tokens",
                                response.tokenUsage().outputTokenCount() == null
                                        ? 0 : response.tokenUsage().outputTokenCount());
                    }
                    traceSpans.tagCurrent("llm.status", "ok");
                } else {
                    traceSpans.tagCurrent("llm.status", "empty");
                }
                return response;
            } catch (RuntimeException ex) {
                traceSpans.tagCurrent("llm.status", "error");
                throw ex;
            }
        });
    }

    private String promptVersion() {
        try {
            return promptLoader.version();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Runs all tool calls requested in one model turn on the shared virtual-thread executor. Each
     * tool gets the configured timeout (shared deadline across the round) and results are collected
     * in the original request order.
     */
    private List<ToolExecutionOutcome> executeTools(Map<String, ToolExecutor> executors,
                                                    List<ToolExecutionRequest> requests,
                                                    String memoryId) throws InterruptedException {
        long timeoutMillis = Math.max(1L, agentProperties.getToolTimeout().toMillis());
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        List<Future<ToolExecutionOutcome>> futures = new ArrayList<>(requests.size());
        for (ToolExecutionRequest request : requests) {
            Callable<ToolExecutionOutcome> task = traceSpans.wrapContext(
                    llmUsageService.wrap(() -> executeTimed(executors, request, memoryId)));
            futures.add(toolExecutor.submit(task));
        }
        List<ToolExecutionOutcome> outcomes = new ArrayList<>(requests.size());
        for (int i = 0; i < requests.size(); i++) {
            ToolExecutionRequest request = requests.get(i);
            Future<ToolExecutionOutcome> future = futures.get(i);
            try {
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0 && !future.isDone()) {
                    future.cancel(true);
                    recordTimeoutSpan(request, timeoutMillis);
                    outcomes.add(timeoutOutcome(request, timeoutMillis));
                    continue;
                }
                outcomes.add(future.get(Math.max(0L, remaining), TimeUnit.NANOSECONDS));
            } catch (TimeoutException ex) {
                future.cancel(true);
                log.warn("Tool '{}' timed out after {}ms", request.name(), timeoutMillis);
                recordTimeoutSpan(request, timeoutMillis);
                outcomes.add(timeoutOutcome(request, timeoutMillis));
            } catch (CancellationException ex) {
                recordTimeoutSpan(request, timeoutMillis);
                outcomes.add(timeoutOutcome(request, timeoutMillis));
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause() == null ? ex : ex.getCause();
                if (cause instanceof TicketTransitionException transitionException) {
                    futures.forEach(pending -> pending.cancel(true));
                    throw transitionException;
                }
                log.warn("Tool '{}' execution failed [traceId={}]: {}", request.name(),
                        MDC.get("traceId"), cause.getMessage());
                outcomes.add(new ToolExecutionOutcome(request, UNAVAILABLE_MESSAGE, timeoutMillis));
            }
        }
        return outcomes;
    }

    private ToolExecutionOutcome executeTimed(Map<String, ToolExecutor> executors,
                                              ToolExecutionRequest request, String memoryId) {
        long started = System.currentTimeMillis();
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("tool.name", request.name());
        String result = traceSpans.observe("tool.execute", tags, () -> {
            String value = executeTool(executors, request, memoryId);
            traceSpans.tagCurrent("tool.status",
                    UNAVAILABLE_MESSAGE.equals(value) ? "unavailable" : "ok");
            return value;
        });
        long latencyMs = System.currentTimeMillis() - started;
        return new ToolExecutionOutcome(request, result, latencyMs);
    }

    private void recordTimeoutSpan(ToolExecutionRequest request, long timeoutMillis) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("tool.name", request.name());
        tags.put("tool.status", "timeout");
        tags.put("tool.latency_ms", Long.toString(timeoutMillis));
        traceSpans.observe("tool.execute", tags, () -> {
            // span already tagged above
        });
    }

    private ToolExecutionOutcome timeoutOutcome(ToolExecutionRequest request, long timeoutMillis) {
        return new ToolExecutionOutcome(request, TIMEOUT_MESSAGE, timeoutMillis);
    }

    private String executeTool(Map<String, ToolExecutor> executors, ToolExecutionRequest request,
                               String memoryId) {
        ToolExecutor executor = executors.get(request.name());
        if (executor == null) {
            return "未知工具: " + request.name();
        }
        try {
            String result = executor.execute(request, memoryId);
            return result == null ? "" : result;
        } catch (TicketTransitionException ex) {
            throw ex;
        } catch (ToolExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof TicketTransitionException transitionException) {
                throw transitionException;
            }
            log.warn("Tool '{}' execution failed [traceId={}]: {}", request.name(),
                    MDC.get("traceId"), cause == null ? ex.getMessage() : cause.getMessage(), cause == null ? ex : cause);
            return UNAVAILABLE_MESSAGE;
        } catch (Exception ex) {
            // Hide internal SQL/class/third-party details from the model; log with traceId only.
            log.warn("Tool '{}' execution failed [traceId={}]: {}", request.name(),
                    MDC.get("traceId"), ex.getMessage(), ex);
            return UNAVAILABLE_MESSAGE;
        }
    }

    private Map<String, ToolExecutor> buildExecutors(Object boundTools) {
        Map<String, ToolExecutor> executors = new LinkedHashMap<>();
        for (Method method : boundTools.getClass().getMethods()) {
            if (method.isAnnotationPresent(Tool.class)) {
                DefaultToolExecutor executor = new DefaultToolExecutor.Builder()
                        .object(boundTools)
                        .originalMethod(method)
                        .methodToInvoke(method)
                        .propagateToolExecutionExceptions(true)
                        .build();
                executors.put(ToolSpecifications.toolNameFrom(method), executor);
            }
        }
        return executors;
    }

    private String memoryId(AgentContext context) {
        if (StringUtils.hasText(context.getConversationId())) {
            return context.getConversationId();
        }
        if (context.getTicketId() != null) {
            return context.getTicketId().toString();
        }
        return "tool-session";
    }

    @PreDestroy
    public void shutdown() {
        toolExecutor.shutdownNow();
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
