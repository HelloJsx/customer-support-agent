package com.support.agent.service;

import java.time.Duration;

/**
 * Cross-instance guard for {@code @Scheduled} tasks so only one instance runs a given task per
 * tick when the application is deployed with multiple replicas.
 */
public interface SchedulerLock {

    /**
     * Runs {@code task} if {@code lockName} can be acquired without waiting; otherwise skips the
     * tick because another instance holds the lock. Implementations release the lock when the task
     * completes (or fails).
     */
    void runExclusive(String lockName, Duration leaseTime, Runnable task);
}
