package com.support.agent.service;

import com.support.agent.config.AiProperties;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
 * provider is temporarily unavailable.
 */
@Service
@RequiredArgsConstructor
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    private final ObjectProvider<ChatModel> chatModelProvider;
    private final ObjectProvider<StreamingChatModel> streamingChatModelProvider;
    private final LlmUsageService llmUsageService;
    private final AiProperties aiProperties;

    public boolean available() {
        return chatModelProvider.getIfAvailable() != null;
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

        try {
            ChatResponse response = chatModel.chat(payload);
            AiMessage aiMessage = response.aiMessage();
            if (aiMessage == null || !StringUtils.hasText(aiMessage.text())) {
                return Optional.empty();
            }
            llmUsageService.record(agent, modelName(response), response.tokenUsage());
            return Optional.of(aiMessage.text().trim());
        } catch (Exception ex) {
            log.warn("LLM call failed, falling back to deterministic answer: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    public Optional<String> completeStreaming(String agent, String systemPrompt, List<ChatMessage> messages,
                                              Consumer<String> onToken) {
        StreamingChatModel streamingChatModel = streamingChatModelProvider.getIfAvailable();
        if (streamingChatModel == null || onToken == null) {
            return complete(agent, systemPrompt, messages);
        }

        List<ChatMessage> payload = buildPayload(systemPrompt, messages);
        if (payload.isEmpty()) {
            return Optional.empty();
        }

        StringBuilder answer = new StringBuilder();
        AtomicReference<ChatResponse> finalResponse = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);

        try {
            ChatRequest request = ChatRequest.builder().messages(payload).build();
            streamingChatModel.chat(request, new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String partialResponse) {
                    if (StringUtils.hasText(partialResponse)) {
                        answer.append(partialResponse);
                        try {
                            onToken.accept(partialResponse);
                        } catch (Exception ex) {
                            log.debug("Token consumer failed: {}", ex.getMessage());
                        }
                    }
                }

                @Override
                public void onCompleteResponse(ChatResponse response) {
                    finalResponse.set(response);
                    latch.countDown();
                }

                @Override
                public void onError(Throwable error) {
                    failure.set(error);
                    latch.countDown();
                }
            });

            long timeoutSeconds = Math.max(1, aiProperties.getTimeout().toSeconds());
            if (!latch.await(timeoutSeconds, TimeUnit.SECONDS)) {
                log.warn("Streaming LLM call timed out after {}s", timeoutSeconds);
                return Optional.empty();
            }
            if (failure.get() != null) {
                log.warn("Streaming LLM call failed: {}", failure.get().getMessage());
                return Optional.empty();
            }
            ChatResponse response = finalResponse.get();
            if (response != null) {
                llmUsageService.record(agent, modelName(response), response.tokenUsage());
            }
            String text = answer.toString().trim();
            if (!StringUtils.hasText(text) && response != null && response.aiMessage() != null
                    && StringUtils.hasText(response.aiMessage().text())) {
                text = response.aiMessage().text().trim();
            }
            return StringUtils.hasText(text) ? Optional.of(text) : Optional.empty();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception ex) {
            log.warn("Streaming LLM call failed, falling back to deterministic answer: {}", ex.getMessage());
            return Optional.empty();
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

    private String modelName(ChatResponse response) {
        return StringUtils.hasText(response.modelName()) ? response.modelName() : aiProperties.getChatModel();
    }
}
