package com.support.agent.service;

import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Background poller that drives approved refunds to completion. Guarded by {@link SchedulerLock}
 * so only one instance polls per tick in multi-instance deployments (events are also claimed
 * atomically in the database). Disable with {@code app.refund.outbox.enabled=false} in tests that
 * trigger processing manually.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.refund.outbox", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RefundOutboxScheduler {

    private static final Logger log = LoggerFactory.getLogger(RefundOutboxScheduler.class);
    private static final String LOCK_NAME = "refund-outbox-poll";
    private static final String REAPER_LOCK_NAME = "refund-outbox-reaper";
    private static final Duration LOCK_LEASE = Duration.ofSeconds(60);

    private final RefundOutboxProcessor processor;
    private final SchedulerLock schedulerLock;

    @Scheduled(fixedDelayString = "${app.refund.outbox.poll-interval-ms:2000}")
    public void poll() {
        schedulerLock.runExclusive(LOCK_NAME, LOCK_LEASE, this::pollLocked);
    }

    @Scheduled(fixedDelayString = "${app.refund.outbox.reaper-interval-ms:30000}")
    public void reapStaleEvents() {
        schedulerLock.runExclusive(REAPER_LOCK_NAME, LOCK_LEASE, this::reapStaleEventsLocked);
    }

    private void pollLocked() {
        try {
            int processed = processor.processDueEvents();
            if (processed > 0) {
                log.info("Processed {} refund outbox event(s)", processed);
            }
        } catch (Exception ex) {
            log.error("Refund outbox poll failed", ex);
        }
    }

    private void reapStaleEventsLocked() {
        try {
            int reclaimed = processor.reclaimStaleEvents();
            if (reclaimed > 0) {
                log.warn("Reclaimed {} refund outbox event(s) stuck in PROCESSING", reclaimed);
            }
        } catch (Exception ex) {
            log.error("Refund outbox stale event reaper failed", ex);
        }
    }
}
