package com.support.agent.service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis-backed scheduler lock ({@code SET NX PX} + token-checked Lua release) so only one
 * instance executes a scheduled task per tick. The lease bounds how long a crashed instance can
 * block the task. When Redis is unavailable the task runs on this instance (fail-open): the
 * guarded tasks are safe under occasional overlap (outbox events are claimed atomically in the
 * database; takeover expiry checks state before releasing).
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.scheduler", name = "lock-store", havingValue = "redis")
public class RedisSchedulerLock implements SchedulerLock {

    private static final String KEY_PREFIX = "scheduler:lock:";
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    @Override
    public void runExclusive(String lockName, Duration leaseTime, Runnable task) {
        String key = KEY_PREFIX + lockName;
        String token = UUID.randomUUID().toString();
        boolean lockHeld = false;
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, token, leaseTime);
            if (Boolean.TRUE.equals(acquired)) {
                lockHeld = true;
            } else if (Boolean.FALSE.equals(acquired)) {
                return;
            } else {
                log.warn("Scheduler lock {} returned no result; skipping tick", lockName);
                return;
            }
        } catch (RuntimeException ex) {
            log.warn("Scheduler lock {} unavailable ({}); running task on this instance",
                    lockName, ex.getMessage());
        }
        try {
            task.run();
        } finally {
            if (lockHeld) {
                release(key, token);
            }
        }
    }

    private void release(String key, String token) {
        try {
            redisTemplate.execute(RELEASE_SCRIPT, List.of(key), token);
        } catch (RuntimeException ex) {
            log.warn("Failed to release scheduler lock {}: {}", key, ex.getMessage());
        }
    }
}
