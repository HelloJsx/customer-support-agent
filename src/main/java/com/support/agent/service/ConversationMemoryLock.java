package com.support.agent.service;

import java.util.function.Supplier;

public interface ConversationMemoryLock {

    <T> T execute(String conversationId, Supplier<T> action);
}
