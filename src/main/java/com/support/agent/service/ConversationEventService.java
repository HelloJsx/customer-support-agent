package com.support.agent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.config.AgentProperties;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Bridges the conversation event bus to Server-Sent Events. Clients subscribe to
 * {@code /api/v1/chat/{conversationId}/events}; human replies and approval/refund system messages
 * are pushed as {@code message} events without the customer having to send another message.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConversationEventService {

    private final ConversationEventBus eventBus;
    private final ObjectMapper objectMapper;
    private final AgentProperties agentProperties;

    public SseEmitter subscribe(String conversationId) {
        SseEmitter emitter = new SseEmitter(agentProperties.getSseTimeout().toMillis());
        AtomicBoolean closed = new AtomicBoolean(false);
        ConversationEventBus.Subscription subscription = eventBus.subscribe(
                conversationId, message -> send(emitter, "message", message));
        Runnable close = () -> {
            if (closed.compareAndSet(false, true)) {
                subscription.close();
            }
        };
        emitter.onCompletion(close);
        emitter.onTimeout(() -> {
            close.run();
            emitter.complete();
        });
        emitter.onError(error -> {
            close.run();
            log.debug("Conversation SSE error for {}: {}", conversationId,
                    error == null ? "unknown" : error.getMessage());
        });
        send(emitter, "connected", Map.of("conversationId", conversationId));
        return emitter;
    }

    private void send(SseEmitter emitter, String event, Object data) {
        try {
            String json = objectMapper.writeValueAsString(data);
            emitter.send(SseEmitter.event().name(event).data(json, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException ex) {
            log.debug("Failed to send conversation SSE event '{}': {}", event, ex.getMessage());
        }
    }
}
