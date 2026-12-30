package com.support.agent.service;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.support.agent.config.AgentProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class TakeoverTimeoutSchedulerTest {

    @Mock
    private TicketService ticketService;
    @Mock
    private SchedulerLock schedulerLock;

    @Test
    void skipsWhenTakeoverTimeoutDisabled() {
        AgentProperties properties = new AgentProperties();
        properties.setTakeoverTimeout(Duration.ZERO);
        TakeoverTimeoutScheduler scheduler = new TakeoverTimeoutScheduler(ticketService, properties, schedulerLock);

        scheduler.releaseExpiredTakeovers();

        verifyNoInteractions(schedulerLock, ticketService);
    }

    @Test
    void releaseSweepRunsThroughSchedulerLock() {
        AgentProperties properties = new AgentProperties();
        properties.setTakeoverTimeout(Duration.ofMinutes(30));
        TakeoverTimeoutScheduler scheduler = new TakeoverTimeoutScheduler(ticketService, properties, schedulerLock);
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);

        scheduler.releaseExpiredTakeovers();

        verify(schedulerLock).runExclusive(eq("takeover-timeout-release"), eq(Duration.ofSeconds(60)),
                task.capture());
        verifyNoInteractions(ticketService);

        task.getValue().run();

        verify(ticketService).releaseExpiredTakeovers();
    }
}
