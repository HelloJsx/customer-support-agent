package com.support.agent.service;

import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.AiProperties;
import com.support.agent.config.PromptLoader;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * Thin wrapper around LangChain4j that degrades gracefully when no model is configured or the
 * provider is temporarily unavailable. Every model call is wrapped in a Micrometer tracing span
 * and its latency, prompt version and token usage are attributed to the current request.
 */
@Service
@RequiredArgsConstructor
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);
    private static final String STREAM_INTERRUPTED_SUFFIX =
            "\n\n（回复生成中断，已展示部分内容；请稍后重试或回复“转人工”由人工客服协助。）";

    private final ObjectProvider<ChatModel> chatModelProvider;
    private final ObjectProvider<StreamingChatModel> streamingChatModelProvider;
    private final LlmUsageService llmUsageService;
    private final AiProperties aiProperties;
    private final PromptLoader promptLoader;
    private final TraceSpans traceSpans;

    public boolean available() {
        return chatModelProvider.getIfAvailable() != null;
    }

    public String modelName() {
        return available() ? aiProperties.getChatModel() : "deterministic";
    }

    public Optional<String> complete(String systemPrompt, String userMessage) {
        return complete("UNKNOWN", systemPrompt, List.of(UserMessage.from(userMessage)));
    }

    public Optional<String> complete(String systemPrompt, List<ChatMessage> messages) {
        return complete("UNKNOWN", systemPrompt, messages);
    }

    public Optional<String> complete(String agent, String systemPrompt, String userMessage) {
        return complete(agent, systemPrompt, List.of(UserMessage.from(userMessage)));
    }

    public Optional<String> complete(String agent, String systemPrompt, List<ChatMessage> messages) {
        ChatModel chatModel = chatModelProvider.getIfAvailable();
        if (chatModel == null) {
            return Optional.empty();
        }

        List<ChatMessage> payload = buildPayload(systemPrompt, messages);
        if (payload.isEmpty()) {
            return Optional.empty();
        }

        String promptVersion = promptVersion();
        Map<String, String> tags = llmTags(agent);
        tags.put("llm.prompt.version", promptVersion);
        return traceSpans.observe("llm.complete", tags, () -> {
            long startedNanos = System.nanoTime();
            try {
                ChatResponse response = chatModel.chat(payload);
                long latencyMs = elapsedMillis(startedNanos);
                AiMessage aiMessage = response == null ? null : response.aiMessage();
                if (aiMessage == null || !StringUtils.hasText(aiMessage.text())) {
                    traceSpans.tagCurrent("llm.status", "empty");
                    return Optional.empty();
                }
                String model = response.modelName();
                recordUsage(agent, model, response.tokenUsage(), promptVersion, latencyMs);
                traceSpans.tagCurrent("llm.model", model == null ? aiProperties.getChatModel() : model);
                traceSpans.tagCurrent("llm.status", "ok");
                return Optional.of(aiMessage.text().trim());
            } catch (Exception ex) {
                traceSpans.tagCurrent("llm.status", "error");
                log.warn("LLM call failed, falling back to deterministic answer: {}", ex.getMessage());
                return Optional.empty();
            }
        });
    }

    public Optional<String> completeStreaming(String agent, String systemPrompt, List<ChatMessage> messages,
                                              Consumer<String> onToken) {
        return completeStreaming(agent, systemPrompt, messages, onToken, null);
    }

    public Optional<String> completeStreaming(String agent, String systemPrompt, List<ChatMessage> messages,
                                              Consumer<String> onToken, Long streamDeadlineNanos) {
        StreamingChatModel streamingChatModel = streamingChatModelProvider.getIfAvailable();
        if (streamingChatModel == null || onToken == null) {
            return complete(agent, systemPrompt, messages);
        }

        List<ChatMessage> payload = buildPayload(systemPrompt, messages);
        if (payload.isEmpty()) {
            return Optional.empty();
        }

        String promptVersion = promptVersion();
        Map<String, String> tags = llmTags(agent);
        tags.put("llm.prompt.version", promptVersion);
        tags.put("llm.streaming", "true");
        return traceSpans.observe("llm.stream", tags, () -> doCompleteStreaming(
                streamingChatModel, agent, payload, onToken, streamDeadlineNanos, promptVersion));
    }

    private Optional<String> doCompleteStreaming(StreamingChatModel streamingChatModel, String agent,
                                                 List<ChatMessage> payload, Consumer<String> onToken,
                                                 Long streamDeadlineNanos, String promptVersion) {
        StringBuilder answer = new StringBuilder();
        AtomicReference<ChatResponse> finalResponse = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean stopped = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);
        long startedNanos = System.nanoTime();

        try {
            ChatRequest request = ChatRequest.builder().messages(payload).build();
            streamingChatModel.chat(request, new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String partialResponse) {
                    if (stopped.get()) {
                        return;
                    }
                    if (StringUtils.hasText(partialResponse)) {
                        answer.append(partialResponse);
                        safeAccept(onToken, partialResponse);
                    }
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

            long timeoutMillis = Math.max(1000L, aiProperties.getTimeout().toMillis());
            if (streamDeadlineNanos != null) {
                long remaining = TimeUnit.NANOSECONDS.toMillis(streamDeadlineNanos - System.nanoTime());
                if (remaining <= 0) {
                    stopped.set(true);
                    traceSpans.tagCurrent("llm.status", "deadline_exceeded");
                    log.warn("Streaming LLM call skipped: pipeline deadline exceeded");
                    return partialOrEmpty(answer, onToken);
                }
                timeoutMillis = Math.min(timeoutMillis, remaining);
            }
            long latencyBudgetMillis = timeoutMillis;
            if (!latch.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
                stopped.set(true);
                traceSpans.tagCurrent("llm.status", "timeout");
                log.warn("Streaming LLM call timed out after {}ms", latencyBudgetMillis);
                return partialOrEmpty(answer, onToken);
            }
            if (failure.get() != null) {
                traceSpans.tagCurrent("llm.status", "error");
                log.warn("Streaming LLM call failed: {}", failure.get().getMessage());
                return partialOrEmpty(answer, onToken);
            }
            ChatResponse response = finalResponse.get();
            long latencyMs = elapsedMillis(startedNanos);
            if (response != null) {
                recordUsage(agent, response.modelName(), response.tokenUsage(), promptVersion, latencyMs);
                traceSpans.tagCurrent("llm.model", response.modelName() == null
                        ? aiProperties.getChatModel() : response.modelName());
            }
            traceSpans.tagCurrent("llm.status", "ok");
            String text = answer.toString().trim();
            if (!StringUtils.hasText(text) && response != null && response.aiMessage() != null
                    && StringUtils.hasText(response.aiMessage().text())) {
                text = response.aiMessage().text().trim();
            }
            return StringUtils.hasText(text) ? Optional.of(text) : Optional.empty();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            traceSpans.tagCurrent("llm.status", "interrupted");
            return Optional.empty();
        } catch (Exception ex) {
            traceSpans.tagCurrent("llm.status", "error");
            log.warn("Streaming LLM call failed: {}", ex.getMessage());
            stopped.set(true);
            return partialOrEmpty(answer, onToken);
        }
    }

    /**
     * If partial tokens were already delivered, append a consistent interruption suffix and stream
     * it too so the client-visible text matches the returned final answer. If nothing was streamed,
     * return empty so callers can safely fall back to a complete deterministic answer.
     */
    private Optional<String> partialOrEmpty(StringBuilder answer, Consumer<String> onToken) {
        if (answer.length() == 0) {
            return Optional.empty();
        }
        answer.append(STREAM_INTERRUPTED_SUFFIX);
        safeAccept(onToken, STREAM_INTERRUPTED_SUFFIX);
        return Optional.of(answer.toString().trim());
    }

    private void safeAccept(Consumer<String> onToken, String token) {
        try {
            onToken.accept(token);
        } catch (Exception ex) {
            log.debug("Token consumer failed: {}", ex.getMessage());
        }
    }

    private List<ChatMessage> buildPayload(String systemPrompt, List<ChatMessage> messages) {
        List<ChatMessage> payload = new ArrayList<>();
        if (StringUtils.hasText(systemPrompt)) {
            payload.add(SystemMessage.from(systemPrompt));
        }
        if (messages != null) {
            payload.addAll(messages);
        }
        return payload;
    }

    private void recordUsage(String agent, String responseModel, TokenUsage tokenUsage,
                             String promptVersion, long latencyMs) {
        String model = StringUtils.hasText(responseModel) ? responseModel : aiProperties.getChatModel();
        llmUsageService.record(agent, model, tokenUsage, promptVersion, latencyMs);
        if (tokenUsage != null) {
            traceSpans.tagCurrent("llm.input_tokens",
                    tokenUsage.inputTokenCount() == null ? 0 : tokenUsage.inputTokenCount());
            traceSpans.tagCurrent("llm.output_tokens",
                    tokenUsage.outputTokenCount() == null ? 0 : tokenUsage.outputTokenCount());
        }
    }

    private Map<String, String> llmTags(String agent) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("llm.agent", agent == null ? "UNKNOWN" : agent);
        tags.put("llm.model", aiProperties.getChatModel());
        return tags;
    }

    private String promptVersion() {
        try {
            return promptLoader.version();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private long elapsedMillis(long startedNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
    }
}
