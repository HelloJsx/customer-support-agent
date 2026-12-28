package com.support.agent.service;

import com.support.agent.agent.ConversationContextState;

public interface ConversationContextStore {

    ConversationContextState get(String conversationId);

    void save(String conversationId, ConversationContextState state);

    void clear(String conversationId);
}
