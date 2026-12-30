package com.support.agent.service;

import com.support.agent.model.dto.chat.MessageView;
import java.util.function.Consumer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * In-process conversation event bus. Subscribers are scoped per conversation; a failed subscriber
 * never blocks delivery to other listeners.
 */
@Component
@ConditionalOnProperty(prefix = "app.events", name = "bus", havingValue = "in-memory", matchIfMissing = true)
public class InMemoryConversationEventBus implements ConversationEventBus {

    private final LocalConversationSubscribers subscribers = new LocalConversationSubscribers();

    @Override
    public Subscription subscribe(String conversationId, Consumer<MessageView> listener) {
        return subscribers.subscribe(conversationId, listener);
    }

    @Override
    public void publish(String conversationId, MessageView message) {
        subscribers.dispatch(conversationId, message);
    }
}
