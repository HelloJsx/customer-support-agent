package com.support.agent.service;

import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Single-instance scheduler lock: runs every task on this instance.
 */
@Component
@ConditionalOnProperty(prefix = "app.scheduler", name = "lock-store", havingValue = "in-memory", matchIfMissing = true)
public class InMemorySchedulerLock implements SchedulerLock {

    @Override
    public void runExclusive(String lockName, Duration leaseTime, Runnable task) {
        task.run();
    }
}
