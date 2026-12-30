package com.support.agent.agent.loop;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.agent.AgentContext;
import com.support.agent.agent.loop.ToolInvocationCollector.ToolInvocation;
import com.support.agent.common.async.AsyncContextPropagation;
import com.support.agent.common.exception.TicketTransitionException;
import com.support.agent.common.observability.TraceSpans;
import com.support.agent.common.util.UntrustedData;
import com.support.agent.config.AgentProperties;
import com.support.agent.config.AiProperties;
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
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolExecutor;
import jakarta.annotation.PreDestroy;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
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
    private static final String DEFAULT_TOOL_PROGRESS = "正在处理您的请求";
    private static final Map<String, String> TOOL_PROGRESS_MESSAGES = Map.of(
            "queryOrder", "正在查询订单信息",
            "queryLogistics", "正在查询物流进度",
            "listCustomerOrders", "正在查询您的订单列表",
            "checkRefundEligibility", "正在校验退款资格",
            "draftRefund", "正在创建退款草稿并提交人工审批",
            "draftPartialRefund", "正在创建部分退款草稿并提交人工审批",
            "escalateTicket", "正在转接人工客服",
            "createTicket", "正在创建服务工单");

    private final ObjectProvider<ChatModel> chatModelProvider;
    private final ObjectProvider<StreamingChatModel> streamingChatModelProvider;
    private final AgentProperties agentProperties;
    private final ObjectMapper objectMapper;
    private final LlmUsageService llmUsageService;
    private final PromptLoader promptLoader;
    private final TraceSpans traceSpans;
    private final AiProperties aiProperties;
    private final ExecutorService toolExecutor = AsyncContextPropagation.newVirtualThreadExecutor();

    @Autowired
    public ToolLoopService(ObjectProvider<ChatModel> chatModelProvider,
                           ObjectProvider<StreamingChatModel> streamingChatModelProvider,
                           AgentProperties agentProperties, ObjectMapper objectMapper,
                           LlmUsageService llmUsageService, PromptLoader promptLoader,
                           TraceSpans traceSpans, AiProperties aiProperties) {
        this.chatModelProvider = chatModelProvider;
        this.streamingChatModelProvider = streamingChatModelProvider;
        this.agentProperties = agentProperties;
        this.objectMapper = objectMapper;
        this.llmUsageService = llmUsageService;
        this.promptLoader = promptLoader;
        this.traceSpans = traceSpans;
        this.aiProperties = aiProperties;
    }

    /** Convenience constructor for tests and direct instantiation (tracing disabled). */
    public ToolLoopService(ObjectProvider<ChatModel> chatModelProvider, AgentProperties agentProperties,
                           ObjectMapper objectMapper, LlmUsageService llmUsageService) {
        this(chatModelProvider, null, agentProperties, objectMapper, llmUsageService,
                new PromptLoader(), TraceSpans.noop(), new AiProperties());
    }

    /** Convenience constructor for tests and direct instantiation (streaming disabled). */
    public ToolLoopService(ObjectProvider<ChatModel> chatModelProvider, AgentProperties agentProperties,
                           ObjectMapper objectMapper, LlmUsageService llmUsageService,
                           PromptLoader promptLoader, TraceSpans traceSpans) {
        this(chatModelProvider, null, agentProperties, objectMapper, llmUsageService,
                promptLoader, traceSpans, new AiProperties());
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
        Set<String> announcedProgress = new HashSet<>();
        StreamingChatModel streamingModel = context.getTokenSink() == null ? null : streamingModel();
        try {
            for (int round = 0; round < maxRounds; round++) {
                ChatRequest request = ChatRequest.builder()
                        .messages(messages)
                        .toolSpecifications(specifications)
                        .build();
                ChatResponse response = streamingModel != null
                        ? chatLlmStreaming(streamingModel, request, context, round)
                        : chatLlm(chatModel, request, context, round);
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
                announceToolProgress(context, toolRequests, announcedProgress);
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

    private void announceToolProgress(AgentContext context, List<ToolExecutionRequest> toolRequests,
                                      Set<String> announced) {
        Consumer<String> progressSink = context.getProgressSink();
        if (progressSink == null) {
            return;
        }
        for (ToolExecutionRequest request : toolRequests) {
            String message = TOOL_PROGRESS_MESSAGES.getOrDefault(
                    request.name() == null ? "" : request.name(), DEFAULT_TOOL_PROGRESS);
            if (!announced.add(message)) {
                continue;
            }
            try {
                progressSink.accept(message);
            } catch (RuntimeException ex) {
                log.debug("Tool progress sink failed: {}", ex.getMessage());
            }
        }
    }

    private StreamingChatModel streamingModel() {
        return streamingChatModelProvider == null ? null : streamingChatModelProvider.getIfAvailable();
    }

    private ChatResponse chatLlm(ChatModel chatModel, ChatRequest request, AgentContext context, int round) {
        String agent = context.getIntent() == null ? "UNKNOWN" : context.getIntent().name();
        String promptVersion = promptVersion();
        Map<String, String> tags = llmTags(agent, promptVersion, round);
        long startedNanos = System.nanoTime();
        return traceSpans.observe("llm.tool_loop", tags, () -> {
            try {
                ChatResponse response = chatModel.chat(request);
                long latencyMs = Math.max(0L,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
                recordLlmResponse(agent, promptVersion, response, latencyMs);
                return response;
            } catch (RuntimeException ex) {
                traceSpans.tagCurrent("llm.status", "error");
                throw ex;
            }
        });
    }

    private ChatResponse chatLlmStreaming(StreamingChatModel streamingChatModel, ChatRequest request,
                                          AgentContext context, int round) {
        String agent = context.getIntent() == null ? "UNKNOWN" : context.getIntent().name();
        String promptVersion = promptVersion();
        Map<String, String> tags = llmTags(agent, promptVersion, round);
        tags.put("llm.streaming", "true");
        long startedNanos = System.nanoTime();
        return traceSpans.observe("llm.tool_loop", tags, () -> {
            StringBuilder streamed = new StringBuilder();
            AtomicReference<ChatResponse> finalResponse = new AtomicReference<>();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicBoolean stopped = new AtomicBoolean(false);
            CountDownLatch latch = new CountDownLatch(1);
            try {
                streamingChatModel.chat(request, new StreamingChatResponseHandler() {
                    @Override
                    public void onPartialResponse(String partialResponse) {
                        if (stopped.get() || !StringUtils.hasText(partialResponse)) {
                            return;
                        }
                        streamed.append(partialResponse);
                        acceptToken(context.getTokenSink(), partialResponse);
                    }

                    @Override
                    public void onCompleteResponse(ChatResponse response) {
                        stopped.set(true);
                        finalResponse.set(response);
                        latch.countDown();
                    }

                    @Override
                    public void onError(Throwable error) {
                        stopped.set(true);
                        failure.set(error);
                        latch.countDown();
                    }
                });
                boolean finished = latch.await(streamingTimeoutMillis(context), TimeUnit.MILLISECONDS);
                if (!finished) {
                    stopped.set(true);
                    traceSpans.tagCurrent("llm.status", "timeout");
                    throw new IllegalStateException("流式工具循环模型调用超时");
                }
                Throwable error = failure.get();
                if (error != null) {
                    traceSpans.tagCurrent("llm.status", "error");
                    throw new IllegalStateException(error.getMessage(), error);
                }
                long latencyMs = Math.max(0L,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
                ChatResponse response = withStreamedText(finalResponse.get(), streamed.toString());
                recordLlmResponse(agent, promptVersion, response, latencyMs);
                return response;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                traceSpans.tagCurrent("llm.status", "error");
                throw new IllegalStateException("流式工具循环模型调用被中断", ex);
            }
        });
    }

    private Map<String, String> llmTags(String agent, String promptVersion, int round) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("llm.agent", agent);
        tags.put("llm.prompt.version", promptVersion);
        tags.put("llm.tool.round", Integer.toString(round + 1));
        return tags;
    }

    private void recordLlmResponse(String agent, String promptVersion, ChatResponse response, long latencyMs) {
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
    }

    private long streamingTimeoutMillis(AgentContext context) {
        long timeoutMillis = Math.max(1000L, aiProperties.getTimeout().toMillis());
        Long deadline = context.getStreamDeadlineNanos();
        if (deadline != null) {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) {
                throw new IllegalStateException("工具循环模型调用超过整体流式预算");
            }
            timeoutMillis = Math.min(timeoutMillis, remaining);
        }
        return timeoutMillis;
    }

    private ChatResponse withStreamedText(ChatResponse response, String streamed) {
        if (response == null) {
            return null;
        }
        AiMessage message = response.aiMessage();
        if (message != null
                && (message.toolExecutionRequests() == null || message.toolExecutionRequests().isEmpty())
                && !StringUtils.hasText(message.text())
                && StringUtils.hasText(streamed)) {
            ChatResponse.Builder builder = ChatResponse.builder().aiMessage(AiMessage.from(streamed));
            if (response.tokenUsage() != null) {
                builder.tokenUsage(response.tokenUsage());
            }
            if (response.modelName() != null) {
                builder.modelName(response.modelName());
            }
            return builder.build();
        }
        return response;
    }

    private void acceptToken(Consumer<String> tokenSink, String delta) {
        if (tokenSink == null) {
            return;
        }
        try {
            tokenSink.accept(delta);
        } catch (RuntimeException ex) {
            log.debug("Token sink failed during tool loop: {}", ex.getMessage());
        }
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
