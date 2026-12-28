package com.support.agent.service;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "app.memory", name = "store", havingValue = "in-memory", matchIfMissing = true)
public class InMemoryConversationMemoryLock implements ConversationMemoryLock {

    private static final int STRIPES = 64;
    private final ReentrantLock[] locks = new ReentrantLock[STRIPES];

    public InMemoryConversationMemoryLock() {
        for (int i = 0; i < STRIPES; i++) {
            locks[i] = new ReentrantLock();
        }
    }

    @Override
    public <T> T execute(String conversationId, Supplier<T> action) {
        int index = Math.floorMod(conversationId == null ? 0 : conversationId.hashCode(), STRIPES);
        ReentrantLock lock = locks[index];
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }
}
