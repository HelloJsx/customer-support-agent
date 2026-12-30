package com.support.agent.service;

import java.time.Duration;

/**
 * Storage backend for chat admission counters: per-customer in-flight concurrency and sliding
 * window request timestamps.
 */
interface ChatAdmissionBackend {

    boolean tryAcquireConcurrency(String customerKey, int maxConcurrent, Duration concurrencyTtl);

    void releaseConcurrency(String customerKey);

    boolean tryAcquireRequest(String customerKey, int maxRequests, long nowMillis, long windowMillis);
}
