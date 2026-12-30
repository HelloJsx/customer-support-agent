package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class InMemorySchedulerLockTest {

    @Test
    void runsTaskDirectly() {
        InMemorySchedulerLock lock = new InMemorySchedulerLock();
        AtomicBoolean ran = new AtomicBoolean(false);

        lock.runExclusive("job", Duration.ofSeconds(5), () -> ran.set(true));

        assertThat(ran).isTrue();
    }
}
