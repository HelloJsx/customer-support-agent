package com.support.agent.service;

import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Background poller that drives approved refunds to completion. Disable with
 * {@code app.refund.outbox.enabled=false} in tests that trigger processing manually.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.refund.outbox", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RefundOutboxScheduler {

    private static final Logger log = LoggerFactory.getLogger(RefundOutboxScheduler.class);

    private final RefundOutboxProcessor processor;

    @Scheduled(fixedDelayString = "${app.refund.outbox.poll-interval-ms:2000}")
    public void poll() {
        try {
            int processed = processor.processDueEvents();
            if (processed > 0) {
                log.info("Processed {} refund outbox event(s)", processed);
            }
        } catch (Exception ex) {
            log.error("Refund outbox poll failed", ex);
        }
    }
}
