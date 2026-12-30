package com.support.agent.service;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Process-local admission counters. Used as the default backend and as the degradation fallback
 * when Redis is unavailable.
 */
class InMemoryChatAdmissionBackend implements ChatAdmissionBackend {

    private final ConcurrentHashMap<String, Integer> activeByCustomer = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, SlidingWindow> windowsByCustomer = new ConcurrentHashMap<>();

    @Override
    public boolean tryAcquireConcurrency(String customerKey, int maxConcurrent, Duration concurrencyTtl) {
        AtomicBoolean admitted = new AtomicBoolean(false);
        activeByCustomer.compute(customerKey, (ignored, current) -> {
            int next = (current == null ? 0 : current) + 1;
            if (next <= maxConcurrent) {
                admitted.set(true);
                return next;
            }
            return current;
        });
        return admitted.get();
    }

    @Override
    public void releaseConcurrency(String customerKey) {
        activeByCustomer.computeIfPresent(customerKey, (ignored, current) ->
                current == null || current <= 1 ? null : current - 1);
    }

    @Override
    public boolean tryAcquireRequest(String customerKey, int maxRequests, long nowMillis, long windowMillis) {
        long cutoff = nowMillis - Math.max(1L, windowMillis);
        SlidingWindow window = windowsByCustomer.computeIfAbsent(customerKey, ignored -> new SlidingWindow());
        synchronized (window) {
            while (!window.timestamps.isEmpty() && window.timestamps.peekFirst() <= cutoff) {
                window.timestamps.pollFirst();
            }
            if (window.timestamps.size() >= maxRequests) {
                return false;
            }
            window.timestamps.addLast(nowMillis);
            return true;
        }
    }

    private static final class SlidingWindow {
        private final Deque<Long> timestamps = new ArrayDeque<>();
    }
}
