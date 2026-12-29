package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.config.ChatLimitProperties;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * Per-customer admission control for chat requests: a sliding-window request rate limit and an
 * in-flight concurrency cap. Permits are released in a finally block for synchronous requests and
 * when the streaming pipeline task finishes, so failed/timed-out requests never leak slots.
 *
 * <p>Limits are held in process memory; in a multi-instance deployment each instance enforces its
 * own share (the same single-instance assumption as the in-memory event bus/memory fallback).</p>
 */
@Service
public class ChatAdmissionService {

    private final ChatLimitProperties properties;
    private final Clock clock;
    private final ConcurrentHashMap<String, Integer> activeByCustomer = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, SlidingWindow> windowsByCustomer = new ConcurrentHashMap<>();

    @Autowired
    public ChatAdmissionService(ChatLimitProperties properties) {
        this(properties, Clock.systemUTC());
    }

    public ChatAdmissionService(ChatLimitProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public Permit acquire(String customerNo) {
        if (!properties.isEnabled()) {
            return Permit.NOOP;
        }
        String key = StringUtils.hasText(customerNo) ? customerNo.trim() : "anonymous";

        int maxConcurrent = properties.getMaxConcurrentPerCustomer();
        if (maxConcurrent > 0) {
            AtomicBoolean admitted = new AtomicBoolean(false);
            activeByCustomer.compute(key, (ignored, current) -> {
                int next = (current == null ? 0 : current) + 1;
                if (next <= maxConcurrent) {
                    admitted.set(true);
                    return next;
                }
                return current;
            });
            if (!admitted.get()) {
                throw new BusinessException(ErrorCode.CHAT_CONCURRENCY_LIMITED,
                        "当前客户对话并发数已达上限（" + maxConcurrent + "），请稍后再试");
            }
        }

        int maxRequests = properties.getMaxRequestsPerWindow();
        if (maxRequests > 0 && !allowRequest(key, maxRequests)) {
            release(key);
            throw new BusinessException(ErrorCode.CHAT_RATE_LIMITED,
                    "对话请求过于频繁（" + formatWindow(properties.getWindow()) + "内最多 "
                            + maxRequests + " 次），请稍后再试");
        }
        return new Permit(() -> release(key));
    }

    private boolean allowRequest(String key, int maxRequests) {
        long now = clock.millis();
        long windowMillis = Math.max(1L, properties.getWindow().toMillis());
        long cutoff = now - windowMillis;
        SlidingWindow window = windowsByCustomer.computeIfAbsent(key, ignored -> new SlidingWindow());
        synchronized (window) {
            while (!window.timestamps.isEmpty() && window.timestamps.peekFirst() <= cutoff) {
                window.timestamps.pollFirst();
            }
            if (window.timestamps.size() >= maxRequests) {
                return false;
            }
            window.timestamps.addLast(now);
            return true;
        }
    }

    private void release(String key) {
        activeByCustomer.computeIfPresent(key, (ignored, current) ->
                current == null || current <= 1 ? null : current - 1);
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

    private static final class SlidingWindow {
        private final Deque<Long> timestamps = new ArrayDeque<>();
    }

    public static final class Permit implements AutoCloseable {

        static final Permit NOOP = new Permit(() -> {
        });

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
