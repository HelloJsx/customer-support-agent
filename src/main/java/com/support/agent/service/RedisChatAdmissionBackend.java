package com.support.agent.service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * Redis-backed admission counters shared across instances. Concurrency uses an integer counter
 * keyed by customer (with a TTL so crashed instances do not leak slots forever); the rate limit
 * uses a per-customer sorted set trimmed to the sliding window. Both mutations run as Lua scripts
 * so check-and-increment is atomic across instances.
 */
@RequiredArgsConstructor
class RedisChatAdmissionBackend implements ChatAdmissionBackend {

    private static final String CONCURRENCY_KEY_PREFIX = "chat:limits:concurrency:";
    private static final String RATE_KEY_PREFIX = "chat:limits:rate:";

    private static final DefaultRedisScript<Long> ACQUIRE_CONCURRENCY_SCRIPT = new DefaultRedisScript<>(
            "local current = tonumber(redis.call('GET', KEYS[1]) or '0') "
                    + "local limit = tonumber(ARGV[1]) "
                    + "if current >= limit then return 0 end "
                    + "redis.call('INCR', KEYS[1]) "
                    + "redis.call('PEXPIRE', KEYS[1], ARGV[2]) "
                    + "return 1",
            Long.class);

    private static final DefaultRedisScript<Long> RELEASE_CONCURRENCY_SCRIPT = new DefaultRedisScript<>(
            "local current = tonumber(redis.call('GET', KEYS[1]) or '0') "
                    + "if current <= 1 then redis.call('DEL', KEYS[1]) "
                    + "else redis.call('DECR', KEYS[1]) end "
                    + "return 1",
            Long.class);

    private static final DefaultRedisScript<Long> ACQUIRE_REQUEST_SCRIPT = new DefaultRedisScript<>(
            "local now = tonumber(ARGV[1]) "
                    + "local window = tonumber(ARGV[2]) "
                    + "local limit = tonumber(ARGV[3]) "
                    + "local cutoff = now - window "
                    + "redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', cutoff) "
                    + "if redis.call('ZCARD', KEYS[1]) >= limit then return 0 end "
                    + "redis.call('ZADD', KEYS[1], now, ARGV[4]) "
                    + "redis.call('PEXPIRE', KEYS[1], window) "
                    + "return 1",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    @Override
    public boolean tryAcquireConcurrency(String customerKey, int maxConcurrent, Duration concurrencyTtl) {
        Long result = redisTemplate.execute(ACQUIRE_CONCURRENCY_SCRIPT,
                List.of(CONCURRENCY_KEY_PREFIX + customerKey),
                String.valueOf(maxConcurrent),
                String.valueOf(Math.max(1L, concurrencyTtl.toMillis())));
        return result != null && result == 1L;
    }

    @Override
    public void releaseConcurrency(String customerKey) {
        redisTemplate.execute(RELEASE_CONCURRENCY_SCRIPT, List.of(CONCURRENCY_KEY_PREFIX + customerKey));
    }

    @Override
    public boolean tryAcquireRequest(String customerKey, int maxRequests, long nowMillis, long windowMillis) {
        long effectiveWindow = Math.max(1L, windowMillis);
        Long result = redisTemplate.execute(ACQUIRE_REQUEST_SCRIPT,
                List.of(RATE_KEY_PREFIX + customerKey),
                String.valueOf(nowMillis),
                String.valueOf(effectiveWindow),
                String.valueOf(maxRequests),
                nowMillis + ":" + UUID.randomUUID());
        return result != null && result == 1L;
    }
}
