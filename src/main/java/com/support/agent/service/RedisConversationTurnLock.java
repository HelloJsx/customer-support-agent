package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.config.ChatConsistencyProperties;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis-backed per-conversation turn lock for multi-instance deployments. The lease bounds a
 * crashed instance; release is token-checked.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.chat.consistency", name = "turn-lock-store",
        havingValue = "redis")
public class RedisConversationTurnLock implements ConversationTurnLock {

    private static final String KEY_PREFIX = "chat:turn:lock:";
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final ChatConsistencyProperties properties;

    @Override
    public <T> T execute(String conversationId, Supplier<T> action) {
        String key = KEY_PREFIX + conversationId;
        String token = UUID.randomUUID().toString();
        boolean held = false;
        boolean unavailable = false;
        try {
            held = acquire(key, token);
        } catch (RuntimeException ex) {
            unavailable = true;
            log.warn("Redis conversation turn lock unavailable: {}", ex.getMessage());
        }
        if (held) {
            try {
                return action.get();
            } finally {
                release(key, token);
            }
        }
        if (Thread.currentThread().isInterrupted()) {
            throw BusinessException.invalidState("等待会话处理被中断，请稍后重试");
        }
        if (unavailable) {
            throw BusinessException.invalidState("会话锁服务暂不可用，请稍后重试");
        }
        throw new BusinessException(ErrorCode.INVALID_STATE, "会话正在处理上一条消息，请稍后重试");
    }

    private boolean acquire(String key, String token) {
        long deadline = System.nanoTime() + properties.getTurnLockWait().toNanos();
        Duration lease = properties.getTurnLockLease();
        while (true) {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, token, lease);
            if (Boolean.TRUE.equals(acquired)) {
                return true;
            }
            if (System.nanoTime() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private void release(String key, String token) {
        try {
            redisTemplate.execute(RELEASE_SCRIPT, List.of(key), token);
        } catch (RuntimeException ex) {
            log.warn("Failed to release conversation turn lock {}: {}", key, ex.getMessage());
        }
    }
}
