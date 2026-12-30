package com.support.agent.service;

import java.util.function.Supplier;

/**
 * Serializes chat turns of the same conversation without holding a database lock across model
 * calls. Different conversations run concurrently.
 */
public interface ConversationTurnLock {

    <T> T execute(String conversationId, Supplier<T> action);
}
