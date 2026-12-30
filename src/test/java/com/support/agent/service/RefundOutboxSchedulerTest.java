package com.support.agent.service;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class RefundOutboxSchedulerTest {

    @Mock
    private RefundOutboxProcessor processor;
    @Mock
    private SchedulerLock schedulerLock;

    @Test
    void pollRunsProcessingThroughSchedulerLock() {
        RefundOutboxScheduler scheduler = new RefundOutboxScheduler(processor, schedulerLock);
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);

        scheduler.poll();

        verify(schedulerLock).runExclusive(eq("refund-outbox-poll"), eq(Duration.ofSeconds(60)), task.capture());
        verifyNoInteractions(processor);

        task.getValue().run();

        verify(processor).processDueEvents();
    }

    @Test
    void reaperRunsThroughSchedulerLock() {
        RefundOutboxScheduler scheduler = new RefundOutboxScheduler(processor, schedulerLock);
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);

        scheduler.reapStaleEvents();

        verify(schedulerLock).runExclusive(eq("refund-outbox-reaper"), eq(Duration.ofSeconds(60)),
                task.capture());
        verifyNoInteractions(processor);

        task.getValue().run();

        verify(processor).reclaimStaleEvents();
    }
}
