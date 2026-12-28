package com.support.agent.service;

import com.support.agent.model.dto.chat.MessageView;
import java.util.function.Consumer;

/**
 * Publishes customer-visible conversation messages (human agent replies and system notices) to
 * active subscribers such as the SSE events endpoint. Reconnect compensation is provided by the
 * incremental {@code afterId} / {@code since} history pull.
 */
public interface ConversationEventBus {

    Subscription subscribe(String conversationId, Consumer<MessageView> listener);

    void publish(String conversationId, MessageView message);

    interface Subscription extends AutoCloseable {

        @Override
        void close();
    }
}
