package com.support.agent.service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis-backed per-conversation lock so the ChatMemory read-modify-write cycle is atomic across
 * instances. Redis failures degrade to lock-free execution because memory operations already
 * degrade gracefully to stateless chat.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.memory", name = "store", havingValue = "redis")
public class RedisConversationMemoryLock implements ConversationMemoryLock {

    private static final Logger log = LoggerFactory.getLogger(RedisConversationMemoryLock.class);
    private static final String KEY_PREFIX = "chat:memory:lock:";
    private static final Duration LOCK_TTL = Duration.ofSeconds(5);
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(5);
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    @Override
    public <T> T execute(String conversationId, Supplier<T> action) {
        String key = KEY_PREFIX + conversationId;
        String token = UUID.randomUUID().toString();
        boolean acquired = acquire(key, token);
        try {
            return action.get();
        } finally {
            if (acquired) {
                release(key, token);
            }
        }
    }

    private boolean acquire(String key, String token) {
        long deadline = System.nanoTime() + WAIT_TIMEOUT.toNanos();
        try {
            while (System.nanoTime() < deadline) {
                Boolean result = redisTemplate.opsForValue().setIfAbsent(key, token, LOCK_TTL);
                if (Boolean.TRUE.equals(result)) {
                    return true;
                }
                Thread.sleep(10L);
            }
            log.warn("Timed out acquiring conversation memory lock; proceeding without lock: {}", key);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ex) {
            log.warn("Redis memory lock unavailable; degrading to lock-free execution: {}", ex.getMessage());
        }
        return false;
    }

    private void release(String key, String token) {
        try {
            redisTemplate.execute(RELEASE_SCRIPT, List.of(key), token);
        } catch (RuntimeException ex) {
            log.warn("Failed to release conversation memory lock: {}", ex.getMessage());
        }
    }
}
