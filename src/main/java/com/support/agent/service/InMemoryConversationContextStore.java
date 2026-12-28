package com.support.agent.service;

import com.support.agent.agent.ConversationContextState;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
@ConditionalOnProperty(prefix = "app.memory", name = "store", havingValue = "in-memory", matchIfMissing = true)
public class InMemoryConversationContextStore implements ConversationContextStore {

    private final Map<String, ConversationContextState> states = new ConcurrentHashMap<>();

    @Override
    public ConversationContextState get(String conversationId) {
        if (!StringUtils.hasText(conversationId)) {
            return ConversationContextState.empty();
        }
        return states.getOrDefault(conversationId, ConversationContextState.empty());
    }

    @Override
    public void save(String conversationId, ConversationContextState state) {
        if (!StringUtils.hasText(conversationId)) {
            return;
        }
        if (state == null) {
            states.remove(conversationId);
        } else {
            states.put(conversationId, state);
        }
    }

    @Override
    public void clear(String conversationId) {
        if (StringUtils.hasText(conversationId)) {
            states.remove(conversationId);
        }
    }
}
