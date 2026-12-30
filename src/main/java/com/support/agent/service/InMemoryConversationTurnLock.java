package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.config.ChatConsistencyProperties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "app.chat.consistency", name = "turn-lock-store",
        havingValue = "in-memory", matchIfMissing = true)
public class InMemoryConversationTurnLock implements ConversationTurnLock {

    private static final int STRIPES = 64;
    private final ReentrantLock[] locks = new ReentrantLock[STRIPES];
    private final ChatConsistencyProperties properties;

    public InMemoryConversationTurnLock(ChatConsistencyProperties properties) {
        this.properties = properties;
        for (int i = 0; i < STRIPES; i++) {
            locks[i] = new ReentrantLock(true);
        }
    }

    @Override
    public <T> T execute(String conversationId, Supplier<T> action) {
        int index = Math.floorMod(conversationId == null ? 0 : conversationId.hashCode(), STRIPES);
        ReentrantLock lock = locks[index];
        boolean acquired;
        try {
            acquired = lock.tryLock(properties.getTurnLockWait().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw BusinessException.invalidState("等待会话处理被中断，请稍后重试");
        }
        if (!acquired) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "会话正在处理上一条消息，请稍后重试");
        }
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }
}
