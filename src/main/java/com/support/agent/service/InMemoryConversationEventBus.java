package com.support.agent.service;

import com.support.agent.model.dto.chat.MessageView;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * In-process conversation event bus. Subscribers are scoped per conversation; a failed subscriber
 * never blocks delivery to other listeners.
 */
@Slf4j
@Component
public class InMemoryConversationEventBus implements ConversationEventBus {

    private final Map<String, Set<Consumer<MessageView>>> subscribers = new ConcurrentHashMap<>();

    @Override
    public Subscription subscribe(String conversationId, Consumer<MessageView> listener) {
        Set<Consumer<MessageView>> listeners = subscribers.computeIfAbsent(
                conversationId, key -> ConcurrentHashMap.newKeySet());
        listeners.add(listener);
        AtomicBoolean closed = new AtomicBoolean(false);
        return () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            listeners.remove(listener);
            if (listeners.isEmpty()) {
                subscribers.remove(conversationId, listeners);
            }
        };
    }

    @Override
    public void publish(String conversationId, MessageView message) {
        Set<Consumer<MessageView>> listeners = subscribers.get(conversationId);
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        for (Consumer<MessageView> listener : listeners) {
            try {
                listener.accept(message);
            } catch (Exception ex) {
                log.debug("Conversation event listener failed for {}: {}", conversationId, ex.getMessage());
            }
        }
    }
}
