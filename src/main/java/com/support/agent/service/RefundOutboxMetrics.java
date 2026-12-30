package com.support.agent.service;

import com.support.agent.config.RefundProperties;
import com.support.agent.model.enums.OutboxStatus;
import com.support.agent.repository.OutboxEventRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Operational gauges for refund outbox health: stale PROCESSING count, oldest pending age,
 * manual reconciliation backlog and retry-exhausted backlog.
 */
@Component
@RequiredArgsConstructor
public class RefundOutboxMetrics {

    private static final EnumSet<OutboxStatus> PENDING_STATUSES = EnumSet.of(
            OutboxStatus.NEW, OutboxStatus.FAILED, OutboxStatus.PROCESSING,
            OutboxStatus.PENDING_CONFIRMATION);

    private final MeterRegistry meterRegistry;
    private final OutboxEventRepository outboxRepository;
    private final RefundProperties properties;

    @PostConstruct
    void register() {
        Gauge.builder("refund.outbox.stale_processing", outboxRepository, repository -> {
            Instant now = Instant.now();
            return repository.countStaleProcessing(OutboxStatus.PROCESSING, now,
                    now.minus(leaseDuration()));
        }).description("Number of refund outbox events stuck in PROCESSING beyond the lease window")
                .register(meterRegistry);
        Gauge.builder("refund.outbox.oldest_pending_seconds", outboxRepository, repository -> {
            Instant oldest = repository.oldestPendingCreatedAt(PENDING_STATUSES);
            return oldest == null ? 0.0 : Math.max(0.0, Duration.between(oldest, Instant.now()).toSeconds());
        }).description("Age in seconds of the oldest non-terminal refund outbox event")
                .register(meterRegistry);
        Gauge.builder("refund.outbox.manual_reconciliation", outboxRepository,
                        repository -> repository.countByStatus(OutboxStatus.MANUAL_RECONCILIATION))
                .description("Number of refund outbox events paused for manual reconciliation")
                .register(meterRegistry);
        Gauge.builder("refund.outbox.retry_exhausted", outboxRepository,
                        repository -> repository.countRetryExhausted(
                                OutboxStatus.FAILED, properties.getOutbox().getMaxRetries()))
                .description("Number of refund outbox events that exhausted retries")
                .register(meterRegistry);
    }

    private Duration leaseDuration() {
        Duration configured = properties.getOutbox().getProcessingTimeout();
        return configured == null || configured.isZero() || configured.isNegative()
                ? Duration.ofMinutes(5) : configured;
    }
}
