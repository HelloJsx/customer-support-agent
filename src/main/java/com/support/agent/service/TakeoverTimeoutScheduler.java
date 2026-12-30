package com.support.agent.service;

import com.support.agent.config.AgentProperties;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically releases human takeovers that exceeded the configured idle timeout so a forgotten
 * takeover never blocks the AI forever. Expired takeovers are also released lazily on the next
 * customer message. Guarded by {@link SchedulerLock} so only one instance runs a release sweep per
 * tick in multi-instance deployments.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TakeoverTimeoutScheduler {

    private static final String LOCK_NAME = "takeover-timeout-release";
    private static final Duration LOCK_LEASE = Duration.ofSeconds(60);

    private final TicketService ticketService;
    private final AgentProperties agentProperties;
    private final SchedulerLock schedulerLock;

    @Scheduled(
            initialDelayString = "${app.agent.takeover-check-interval-ms:300000}",
            fixedDelayString = "${app.agent.takeover-check-interval-ms:300000}")
    public void releaseExpiredTakeovers() {
        Duration timeout = agentProperties.getTakeoverTimeout();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            return;
        }
        schedulerLock.runExclusive(LOCK_NAME, LOCK_LEASE, this::releaseExpiredLocked);
    }

    private void releaseExpiredLocked() {
        try {
            int released = ticketService.releaseExpiredTakeovers();
            if (released > 0) {
                log.info("Auto-released {} expired human takeover(s)", released);
            }
        } catch (Exception ex) {
            log.warn("Human takeover timeout check failed: {}", ex.getMessage());
        }
    }
}
