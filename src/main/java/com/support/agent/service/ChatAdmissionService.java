package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.config.ChatLimitProperties;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * Per-customer admission control for chat requests: a sliding-window request rate limit and an
 * in-flight concurrency cap. Permits are released in a finally block for synchronous requests and
 * when the streaming pipeline task finishes, so failed/timed-out requests never leak slots.
 *
 * <p>Counters live in Redis when {@code app.chat.limits.store=redis} (shared across instances) and
 * in process memory otherwise. Redis failures degrade to local counters instead of failing chat
 * requests.</p>
 */
@Slf4j
@Service
public class ChatAdmissionService {

    private static final String STORE_REDIS = "redis";
    private static final Duration DEFAULT_CONCURRENCY_TTL = Duration.ofMinutes(10);

    private final ChatLimitProperties properties;
    private final Clock clock;
    private final ChatAdmissionBackend primary;
    private final ChatAdmissionBackend fallback;
    private final AtomicInteger activeRequests = new AtomicInteger();

    @Autowired
    public ChatAdmissionService(ChatLimitProperties properties, StringRedisTemplate redisTemplate) {
        this(properties, Clock.systemUTC(), redisTemplate);
    }

    public ChatAdmissionService(ChatLimitProperties properties) {
        this(properties, Clock.systemUTC(), null);
    }

    public ChatAdmissionService(ChatLimitProperties properties, Clock clock) {
        this(properties, clock, null);
    }

    ChatAdmissionService(ChatLimitProperties properties, Clock clock, StringRedisTemplate redisTemplate) {
        this.properties = properties;
        this.clock = clock;
        if (redisTemplate != null && STORE_REDIS.equalsIgnoreCase(properties.getStore())) {
            this.primary = new RedisChatAdmissionBackend(redisTemplate);
            this.fallback = new InMemoryChatAdmissionBackend();
        } else {
            this.primary = new InMemoryChatAdmissionBackend();
            this.fallback = this.primary;
        }
    }

    public Permit acquire(String customerNo) {
        activeRequests.incrementAndGet();
        try {
            if (!properties.isEnabled()) {
                return new Permit(activeRequests::decrementAndGet);
            }
            String key = StringUtils.hasText(customerNo) ? customerNo.trim() : "anonymous";

            int maxConcurrent = properties.getMaxConcurrentPerCustomer();
            Runnable releaseConcurrency = () -> {
            };
            if (maxConcurrent > 0) {
                Duration concurrencyTtl = concurrencyTtl();
                ChatAdmissionBackend backend = primary;
                boolean admitted;
                try {
                    admitted = primary.tryAcquireConcurrency(key, maxConcurrent, concurrencyTtl);
                } catch (RuntimeException ex) {
                    log.warn("Admission concurrency store unavailable; falling back to local counters: {}",
                            ex.getMessage());
                    backend = fallback;
                    admitted = fallback.tryAcquireConcurrency(key, maxConcurrent, concurrencyTtl);
                }
                if (!admitted) {
                    throw new BusinessException(ErrorCode.CHAT_CONCURRENCY_LIMITED,
                            "当前客户对话并发数已达上限（" + maxConcurrent + "），请稍后再试");
                }
                ChatAdmissionBackend releaseBackend = backend;
                releaseConcurrency = () -> releaseQuietly(releaseBackend, key);
            }

            int maxRequests = properties.getMaxRequestsPerWindow();
            if (maxRequests > 0) {
                long now = clock.millis();
                long windowMillis = Math.max(1L, properties.getWindow().toMillis());
                boolean allowed;
                try {
                    allowed = primary.tryAcquireRequest(key, maxRequests, now, windowMillis);
                } catch (RuntimeException ex) {
                    log.warn("Admission rate store unavailable; falling back to local counters: {}",
                            ex.getMessage());
                    allowed = fallback.tryAcquireRequest(key, maxRequests, now, windowMillis);
                }
                if (!allowed) {
                    releaseConcurrency.run();
                    throw new BusinessException(ErrorCode.CHAT_RATE_LIMITED,
                            "对话请求过于频繁（" + formatWindow(properties.getWindow()) + "内最多 "
                                    + maxRequests + " 次），请稍后再试");
                }
            }
            Runnable releaseConcurrencyCounted = releaseConcurrency;
            return new Permit(() -> {
                releaseConcurrencyCounted.run();
                activeRequests.decrementAndGet();
            });
        } catch (RuntimeException ex) {
            activeRequests.decrementAndGet();
            throw ex;
        }
    }

    /** Chat requests currently being processed on this instance (sync and streaming). */
    public int activeRequests() {
        return activeRequests.get();
    }

    private Duration concurrencyTtl() {
        Duration ttl = properties.getConcurrencyTtl();
        return ttl == null || ttl.isNegative() || ttl.isZero() ? DEFAULT_CONCURRENCY_TTL : ttl;
    }

    private void releaseQuietly(ChatAdmissionBackend backend, String key) {
        try {
            backend.releaseConcurrency(key);
        } catch (RuntimeException ex) {
            log.warn("Failed to release admission concurrency permit for {}: {}", key, ex.getMessage());
        }
    }

    private String formatWindow(Duration window) {
        if (window == null) {
            return "规定时间";
        }
        long seconds = Math.max(1L, window.toSeconds());
        if (seconds % 60 == 0) {
            return (seconds / 60) + " 分钟";
        }
        return seconds + " 秒";
    }

    public static final class Permit implements AutoCloseable {

        private final Runnable release;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private Permit(Runnable release) {
            this.release = release;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                release.run();
            }
        }
    }
}
