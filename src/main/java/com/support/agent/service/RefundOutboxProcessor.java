package com.support.agent.service;

import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.RefundProperties;
import com.support.agent.model.entity.OutboxEvent;
import com.support.agent.model.enums.OutboxStatus;
import com.support.agent.payment.RefundGateway;
import com.support.agent.payment.RefundGatewayRequest;
import com.support.agent.payment.RefundGatewayResult;
import com.support.agent.payment.RefundGatewayUnknownResultException;
import com.support.agent.repository.OutboxEventRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Polls outbox events, claims each one with a lease and claim version, and executes the refund
 * through the configured {@link RefundGateway}. Explicit failures are retried with backoff; an
 * unknown gateway outcome (timeout / lost response) is confirmed via {@link RefundGateway#query}
 * using the original idempotency key instead of being treated as a failure. Expired executors can
 * never write back because every state transition checks the claim version.
 */
@Component
@RequiredArgsConstructor
public class RefundOutboxProcessor {

    private static final Logger log = LoggerFactory.getLogger(RefundOutboxProcessor.class);
    private static final Duration DEFAULT_LEASE = Duration.ofMinutes(5);
    private static final int MAX_ERROR_LENGTH = 1000;

    private final OutboxEventRepository outboxRepository;
    private final RefundExecutionService refundExecutionService;
    private final RefundGateway refundGateway;
    private final RefundProperties properties;
    private final PlatformTransactionManager transactionManager;
    private final TraceSpans traceSpans;

    private final String instanceId = UUID.randomUUID().toString().substring(0, 8);

    public int processDueEvents() {
        RefundProperties.Outbox config = properties.getOutbox();
        Instant now = Instant.now();
        List<OutboxEvent> due = outboxRepository.findDueEvents(
                OutboxService.REFUND_EXECUTION_REQUESTED,
                EnumSet.of(OutboxStatus.NEW, OutboxStatus.FAILED),
                OutboxStatus.PENDING_CONFIRMATION,
                config.getMaxRetries(),
                now,
                PageRequest.of(0, config.getBatchSize()));
        int processed = 0;
        for (OutboxEvent candidate : due) {
            String owner = "proc-" + instanceId + "-"
                    + UUID.randomUUID().toString().substring(0, 8);
            OutboxEvent claimed = claim(candidate.getId(), owner, now);
            if (claimed == null) {
                continue;
            }
            processClaimed(claimed);
            processed++;
        }
        return processed;
    }

    /**
     * Reclaims outbox events whose lease expired while in {@code PROCESSING}. Events that never
     * attempted the gateway call are safely retried (counting as a retry with backoff); events that
     * may have reached the gateway switch to result confirmation (query by idempotency key) or
     * manual reconciliation when the channel cannot query/idempotently retry.
     */
    public int reclaimStaleEvents() {
        RefundProperties.Outbox config = properties.getOutbox();
        Duration timeout = config.getProcessingTimeout();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            return 0;
        }
        Instant now = Instant.now();
        List<OutboxEvent> stale = outboxRepository.findStaleEvents(
                OutboxStatus.PROCESSING,
                now,
                now.minus(leaseDuration(config)),
                PageRequest.of(0, config.getBatchSize()));
        int reclaimed = 0;
        for (OutboxEvent event : stale) {
            boolean handled = event.getGatewayAttemptedAt() == null
                    ? reclaimBeforeGatewayAttempt(event, now, timeout, config)
                    : reclaimAfterGatewayAttempt(event, now, timeout);
            if (handled) {
                reclaimed++;
            }
        }
        return reclaimed;
    }

    private OutboxEvent claim(UUID eventId, String owner, Instant now) {
        RefundProperties.Outbox config = properties.getOutbox();
        Instant leaseExpiresAt = now.plus(leaseDuration(config));
        return transactionManager().execute(status -> {
            int updated = outboxRepository.claim(
                    eventId,
                    OutboxStatus.PROCESSING,
                    EnumSet.of(OutboxStatus.NEW, OutboxStatus.FAILED),
                    OutboxStatus.PENDING_CONFIRMATION,
                    config.getMaxRetries(),
                    owner,
                    leaseExpiresAt,
                    now);
            if (updated <= 0) {
                return null;
            }
            return outboxRepository.findById(eventId).orElse(null);
        });
    }

    private void processClaimed(OutboxEvent event) {
        if (event.getGatewayAttemptedAt() != null) {
            processConfirmation(event);
            return;
        }
        processFresh(event);
    }

    private void processFresh(OutboxEvent event) {
        String refundNo = event.getAggregateKey();
        long claimVersion = event.getClaimVersion();
        RefundGatewayRequest request;
        try {
            Optional<RefundGatewayRequest> started = refundExecutionService.startExecution(refundNo);
            if (started.isEmpty()) {
                markSentOnly(event.getId(), claimVersion);
                return;
            }
            request = started.get();
        } catch (RuntimeException ex) {
            handleFailure(event, refundNo, describe(ex));
            return;
        }

        Boolean attempted = transactionManager().execute(status ->
                outboxRepository.markGatewayAttempted(
                        event.getId(), OutboxStatus.PROCESSING, claimVersion, Instant.now(), Instant.now()) > 0);
        if (!Boolean.TRUE.equals(attempted)) {
            log.warn("Skipping stale refund outbox executor before gateway call: eventId={}, refundNo={}, version={}",
                    event.getId(), refundNo, claimVersion);
            return;
        }

        RefundGatewayResult result;
        try {
            result = executeGateway(request);
        } catch (RefundGatewayUnknownResultException ex) {
            handleUnknownOutcome(event, refundNo, describe(ex));
            return;
        } catch (RuntimeException ex) {
            result = RefundGatewayResult.failure(describe(ex));
        }
        completeOrFail(event, refundNo, result);
    }

    private void processConfirmation(OutboxEvent event) {
        String refundNo = event.getAggregateKey();
        long claimVersion = event.getClaimVersion();
        RefundGatewayRequest request;
        try {
            Optional<RefundGatewayRequest> started = refundExecutionService.startExecution(refundNo);
            if (started.isEmpty()) {
                markSentOnly(event.getId(), claimVersion);
                return;
            }
            request = started.get();
        } catch (RuntimeException ex) {
            handleFailure(event, refundNo, describe(ex));
            return;
        }

        if (refundGateway.supportsQuery()) {
            Optional<RefundGatewayResult> queried = queryGateway(request);
            if (queried.isEmpty()) {
                rescheduleOrManual(event, refundNo, "渠道查单暂未确认结果");
                return;
            }
            completeOrFail(event, refundNo, queried.get());
            return;
        }
        if (refundGateway.supportsIdempotentRetry()) {
            RefundGatewayResult result;
            try {
                result = executeGateway(request);
            } catch (RefundGatewayUnknownResultException ex) {
                rescheduleOrManual(event, refundNo, describe(ex));
                return;
            } catch (RuntimeException ex) {
                result = RefundGatewayResult.failure(describe(ex));
            }
            completeOrFail(event, refundNo, result);
            return;
        }
        transitionManualReconciliation(event, refundNo,
                "渠道不支持查单或可靠幂等，退款结果未知");
    }

    private void completeOrFail(OutboxEvent event, String refundNo, RefundGatewayResult result) {
        if (result == null) {
            handleFailure(event, refundNo, "退款网关返回为空");
            return;
        }
        if (result.success()) {
            completeSuccess(event, refundNo, result);
        } else {
            handleFailure(event, refundNo, result.failureReason());
        }
    }

    private void completeSuccess(OutboxEvent event, String refundNo, RefundGatewayResult result) {
        Boolean completed = transactionManager().execute(status -> {
            int updated = outboxRepository.markSent(
                    event.getId(), OutboxStatus.PROCESSING, OutboxStatus.SENT,
                    event.getClaimVersion(), Instant.now());
            if (updated <= 0) {
                return false;
            }
            refundExecutionService.completeExecution(refundNo, result);
            return true;
        });
        if (!Boolean.TRUE.equals(completed)) {
            log.warn("Ignoring stale refund completion: eventId={}, refundNo={}, version={}",
                    event.getId(), refundNo, event.getClaimVersion());
        }
    }

    private void markSentOnly(UUID eventId, long claimVersion) {
        transactionManager().execute(status -> outboxRepository.markSent(
                eventId, OutboxStatus.PROCESSING, OutboxStatus.SENT, claimVersion, Instant.now()));
    }

    private void handleUnknownOutcome(OutboxEvent event, String refundNo, String reason) {
        if (refundGateway.supportsQuery() || refundGateway.supportsIdempotentRetry()) {
            transitionPendingConfirmation(event, refundNo, reason);
        } else {
            transitionManualReconciliation(event, refundNo, reason);
        }
    }

    private void transitionPendingConfirmation(OutboxEvent event, String refundNo, String reason) {
        Instant now = Instant.now();
        String message = "退款结果待确认：" + safeReason(reason);
        Boolean marked = transactionManager().execute(status -> {
            int updated = outboxRepository.markPendingConfirmation(
                    event.getId(), OutboxStatus.PROCESSING, OutboxStatus.PENDING_CONFIRMATION,
                    event.getClaimVersion(), event.getConfirmationAttempts(),
                    truncate(message), now, now);
            if (updated <= 0) {
                return false;
            }
            refundExecutionService.markPendingConfirmation(refundNo, reason);
            return true;
        });
        if (Boolean.TRUE.equals(marked)) {
            log.warn("Refund outcome unknown, awaiting confirmation: refundNo={}, reason={}", refundNo, reason);
        } else {
            log.warn("Ignoring stale refund unknown-outcome transition: eventId={}, refundNo={}",
                    event.getId(), refundNo);
        }
    }

    private void rescheduleOrManual(OutboxEvent event, String refundNo, String reason) {
        RefundProperties.Outbox config = properties.getOutbox();
        int attempts = event.getConfirmationAttempts() + 1;
        if (attempts >= config.getMaxConfirmationAttempts()) {
            transitionManualReconciliation(event, refundNo,
                    "多次查单仍未确认退款结果（尝试 " + attempts + " 次）：" + safeReason(reason));
            return;
        }
        Instant now = Instant.now();
        Duration backoff = config.getRetryBackoff() == null ? Duration.ZERO : config.getRetryBackoff();
        Instant nextRetryAt = now.plus(backoff.multipliedBy(attempts));
        String message = "退款结果待确认（第 " + attempts + " 次查单未确认）：" + safeReason(reason);
        Boolean marked = transactionManager().execute(status -> {
            int updated = outboxRepository.markPendingConfirmation(
                    event.getId(), OutboxStatus.PROCESSING, OutboxStatus.PENDING_CONFIRMATION,
                    event.getClaimVersion(), attempts, truncate(message), nextRetryAt, now);
            if (updated <= 0) {
                return false;
            }
            refundExecutionService.markPendingConfirmation(refundNo, reason);
            return true;
        });
        if (Boolean.TRUE.equals(marked)) {
            log.warn("Refund result still unconfirmed ({}/{}): refundNo={}, reason={}",
                    attempts, config.getMaxConfirmationAttempts(), refundNo, reason);
        }
    }

    private void transitionManualReconciliation(OutboxEvent event, String refundNo, String reason) {
        Instant now = Instant.now();
        String message = truncate("需人工对账：" + safeReason(reason));
        Boolean marked = transactionManager().execute(status -> {
            int updated = outboxRepository.markManualReconciliation(
                    event.getId(), OutboxStatus.PROCESSING, OutboxStatus.MANUAL_RECONCILIATION,
                    event.getClaimVersion(), message, now);
            if (updated <= 0) {
                return false;
            }
            refundExecutionService.recordManualReconciliation(refundNo, reason);
            return true;
        });
        if (Boolean.TRUE.equals(marked)) {
            log.error("Refund moved to manual reconciliation: eventId={}, refundNo={}, reason={}",
                    event.getId(), refundNo, reason);
        }
    }

    private void handleFailure(OutboxEvent event, String refundNo, String reason) {
        RefundProperties.Outbox config = properties.getOutbox();
        String safeReason = reason == null ? "未知错误" : reason;
        int newRetryCount = event.getRetryCount() + 1;
        boolean finalFailure = newRetryCount >= config.getMaxRetries();
        Instant now = Instant.now();
        Instant nextRetryAt = null;
        if (!finalFailure) {
            Duration backoff = config.getRetryBackoff() == null ? Duration.ZERO : config.getRetryBackoff();
            nextRetryAt = now.plus(backoff.multipliedBy(newRetryCount));
        }
        Instant finalNextRetryAt = nextRetryAt;
        Boolean applied = transactionManager().execute(status -> {
            int updated = outboxRepository.failAttempt(
                    event.getId(), OutboxStatus.PROCESSING, OutboxStatus.FAILED,
                    event.getClaimVersion(), newRetryCount, truncate(safeReason),
                    finalNextRetryAt, now);
            if (updated <= 0) {
                return false;
            }
            refundExecutionService.recordFailure(refundNo, safeReason, finalFailure);
            return true;
        });
        if (!Boolean.TRUE.equals(applied)) {
            log.warn("Ignoring stale refund failure update: eventId={}, refundNo={}, version={}",
                    event.getId(), refundNo, event.getClaimVersion());
            return;
        }
        if (finalFailure) {
            log.error("Refund outbox event exhausted retries: eventId={}, refundNo={}, error={}",
                    event.getId(), refundNo, safeReason);
        } else {
            log.warn("Refund execution failed, scheduling retry {}/{}: refundNo={}, error={}",
                    newRetryCount, config.getMaxRetries(), refundNo, safeReason);
        }
    }

    private boolean reclaimBeforeGatewayAttempt(OutboxEvent event, Instant now, Duration timeout,
                                                RefundProperties.Outbox config) {
        int newRetryCount = event.getRetryCount() + 1;
        boolean finalFailure = newRetryCount >= config.getMaxRetries();
        String reason = "事件处理超时（PROCESSING 超过 " + Math.max(1L, timeout.toSeconds()) + " 秒未完成）";
        Duration backoff = config.getRetryBackoff() == null ? Duration.ZERO : config.getRetryBackoff();
        Instant nextRetryAt = finalFailure ? null : now.plus(backoff.multipliedBy(newRetryCount));
        String refundNo = event.getAggregateKey();
        Boolean reclaimed = transactionManager().execute(status -> {
            int updated = outboxRepository.reclaimStale(
                    event.getId(),
                    OutboxStatus.FAILED,
                    OutboxStatus.PROCESSING,
                    event.getClaimVersion(),
                    newRetryCount,
                    reason,
                    nextRetryAt,
                    now);
            if (updated <= 0) {
                return false;
            }
            refundExecutionService.recordFailure(refundNo, reason, finalFailure);
            return true;
        });
        if (!Boolean.TRUE.equals(reclaimed)) {
            return false;
        }
        if (finalFailure) {
            log.error("Stale refund outbox event exhausted retries: eventId={}, refundNo={}",
                    event.getId(), refundNo);
        } else {
            log.warn("Reclaimed stale refund outbox event before gateway call: eventId={}, refundNo={}, retry {}/{}",
                    event.getId(), refundNo, newRetryCount, config.getMaxRetries());
        }
        return true;
    }

    private boolean reclaimAfterGatewayAttempt(OutboxEvent event, Instant now, Duration timeout) {
        String refundNo = event.getAggregateKey();
        String reason = "事件处理超时且已发起退款渠道调用，结果待确认（PROCESSING 超过 "
                + Math.max(1L, timeout.toSeconds()) + " 秒未完成）";
        if (refundGateway.supportsQuery() || refundGateway.supportsIdempotentRetry()) {
            Boolean reclaimed = transactionManager().execute(status -> {
                int updated = outboxRepository.reclaimToPendingConfirmation(
                        event.getId(), OutboxStatus.PROCESSING, OutboxStatus.PENDING_CONFIRMATION,
                        event.getClaimVersion(), truncate(reason), now, now);
                if (updated <= 0) {
                    return false;
                }
                refundExecutionService.markPendingConfirmation(refundNo, reason);
                return true;
            });
            if (Boolean.TRUE.equals(reclaimed)) {
                log.warn("Expired executor had a gateway attempt, moved to confirmation: eventId={}, refundNo={}",
                        event.getId(), refundNo);
            }
            return Boolean.TRUE.equals(reclaimed);
        }
        Boolean reclaimed = transactionManager().execute(status -> {
            int updated = outboxRepository.reclaimToManualReconciliation(
                    event.getId(), OutboxStatus.PROCESSING, OutboxStatus.MANUAL_RECONCILIATION,
                    event.getClaimVersion(), truncate("需人工对账：" + reason), now);
            if (updated <= 0) {
                return false;
            }
            refundExecutionService.recordManualReconciliation(refundNo, reason);
            return true;
        });
        if (Boolean.TRUE.equals(reclaimed)) {
            log.error("Expired executor with unknown channel result moved to manual reconciliation: "
                    + "eventId={}, refundNo={}", event.getId(), refundNo);
        }
        return Boolean.TRUE.equals(reclaimed);
    }

    private RefundGatewayResult executeGateway(RefundGatewayRequest request) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("refund.no", request.refundNo());
        tags.put("order.no", request.orderNo());
        tags.put("refund.gateway", properties.getGateway());
        return traceSpans.observe("refund.gateway_execute", tags, () -> {
            try {
                RefundGatewayResult result = refundGateway.execute(request);
                if (result == null) {
                    traceSpans.tagCurrent("refund.gateway.status", "empty");
                    return RefundGatewayResult.failure("退款网关返回为空");
                }
                traceSpans.tagCurrent("refund.gateway.status", result.success() ? "ok" : "failed");
                return result;
            } catch (RefundGatewayUnknownResultException ex) {
                traceSpans.tagCurrent("refund.gateway.status", "unknown");
                throw ex;
            } catch (RuntimeException ex) {
                traceSpans.tagCurrent("refund.gateway.status", "error");
                throw ex;
            }
        });
    }

    private Optional<RefundGatewayResult> queryGateway(RefundGatewayRequest request) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("refund.no", request.refundNo());
        tags.put("order.no", request.orderNo());
        tags.put("refund.gateway", properties.getGateway());
        return traceSpans.observe("refund.gateway_query", tags, () -> {
            try {
                Optional<RefundGatewayResult> result = refundGateway.query(request);
                traceSpans.tagCurrent("refund.gateway.status",
                        result == null || result.isEmpty() ? "unknown" : (result.get().success() ? "ok" : "failed"));
                return result == null ? Optional.empty() : result;
            } catch (RuntimeException ex) {
                traceSpans.tagCurrent("refund.gateway.status", "unknown");
                log.warn("Refund gateway query failed: refundNo={}, error={}", request.refundNo(), describe(ex));
                return Optional.empty();
            }
        });
    }

    private Duration leaseDuration(RefundProperties.Outbox config) {
        Duration configured = config.getProcessingTimeout();
        return configured == null || configured.isZero() || configured.isNegative()
                ? DEFAULT_LEASE : configured;
    }

    private String safeReason(String reason) {
        return reason == null || reason.isBlank() ? "未知原因" : reason;
    }

    private String truncate(String value) {
        return value.length() <= MAX_ERROR_LENGTH ? value : value.substring(0, MAX_ERROR_LENGTH);
    }

    private TransactionTemplate transactionManager() {
        return new TransactionTemplate(transactionManager);
    }

    private String describe(RuntimeException ex) {
        return ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
    }
}
