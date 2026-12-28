package com.support.agent.service;

import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.RefundProperties;
import com.support.agent.model.entity.OutboxEvent;
import com.support.agent.model.enums.OutboxStatus;
import com.support.agent.payment.RefundGateway;
import com.support.agent.payment.RefundGatewayRequest;
import com.support.agent.payment.RefundGatewayResult;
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
 * Polls outbox events, claims each one atomically and executes the refund through the configured
 * {@link RefundGateway}. Failed attempts are retried with backoff until max retries is reached.
 */
@Component
@RequiredArgsConstructor
public class RefundOutboxProcessor {

    private static final Logger log = LoggerFactory.getLogger(RefundOutboxProcessor.class);

    private final OutboxEventRepository outboxRepository;
    private final RefundExecutionService refundExecutionService;
    private final RefundGateway refundGateway;
    private final RefundProperties properties;
    private final PlatformTransactionManager transactionManager;
    private final TraceSpans traceSpans;

    public int processDueEvents() {
        RefundProperties.Outbox config = properties.getOutbox();
        Instant now = Instant.now();
        List<OutboxEvent> due = outboxRepository.findDueEvents(
                OutboxService.REFUND_EXECUTION_REQUESTED,
                EnumSet.of(OutboxStatus.NEW, OutboxStatus.FAILED),
                now,
                config.getMaxRetries(),
                PageRequest.of(0, config.getBatchSize()));
        int processed = 0;
        for (OutboxEvent event : due) {
            if (!claim(event.getId())) {
                continue;
            }
            processClaimed(event.getId(), event.getAggregateKey());
            processed++;
        }
        return processed;
    }

    private boolean claim(UUID eventId) {
        Integer updated = transactionManager().execute(status -> outboxRepository.claim(
                eventId,
                OutboxStatus.PROCESSING,
                EnumSet.of(OutboxStatus.NEW, OutboxStatus.FAILED),
                Instant.now()));
        return updated != null && updated > 0;
    }

    private void processClaimed(UUID eventId, String refundNo) {
        RefundGatewayResult result;
        try {
            Optional<RefundGatewayRequest> request = refundExecutionService.startExecution(refundNo);
            if (request.isEmpty()) {
                transactionManager().executeWithoutResult(status -> markSentInternal(eventId));
                return;
            }
            try {
                result = executeGateway(request.get());
            } catch (RuntimeException ex) {
                result = RefundGatewayResult.failure(describe(ex));
            }
        } catch (RuntimeException ex) {
            result = RefundGatewayResult.failure(describe(ex));
        }

        RefundGatewayResult finalResult = result;
        if (finalResult.success()) {
            transactionManager().executeWithoutResult(status -> {
                refundExecutionService.completeExecution(refundNo, finalResult);
                markSentInternal(eventId);
            });
        } else {
            transactionManager().executeWithoutResult(status ->
                    handleFailureInternal(eventId, refundNo, finalResult.failureReason()));
        }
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
            } catch (RuntimeException ex) {
                traceSpans.tagCurrent("refund.gateway.status", "error");
                throw ex;
            }
        });
    }

    private void markSentInternal(UUID eventId) {
        outboxRepository.findById(eventId).ifPresent(event -> {
            if (event.getStatus() == OutboxStatus.SENT) {
                return;
            }
            event.setStatus(OutboxStatus.SENT);
            event.setLastError(null);
            event.setNextRetryAt(null);
            outboxRepository.save(event);
        });
    }

    private void handleFailureInternal(UUID eventId, String refundNo, String reason) {
        OutboxEvent event = outboxRepository.findById(eventId).orElse(null);
        if (event == null) {
            return;
        }
        String safeReason = reason == null ? "未知错误" : reason;
        int newRetryCount = event.getRetryCount() + 1;
        RefundProperties.Outbox config = properties.getOutbox();
        boolean finalFailure = newRetryCount >= config.getMaxRetries();
        event.setRetryCount(newRetryCount);
        event.setStatus(OutboxStatus.FAILED);
        event.setLastError(safeReason.length() <= 1000 ? safeReason : safeReason.substring(0, 1000));
        if (finalFailure) {
            event.setNextRetryAt(null);
            log.error("Refund outbox event exhausted retries: eventId={}, refundNo={}, error={}",
                    eventId, refundNo, safeReason);
        } else {
            Duration backoff = config.getRetryBackoff() == null ? Duration.ZERO : config.getRetryBackoff();
            event.setNextRetryAt(Instant.now().plus(backoff.multipliedBy(newRetryCount)));
            log.warn("Refund execution failed, scheduling retry {}/{}: refundNo={}, error={}",
                    newRetryCount, config.getMaxRetries(), refundNo, safeReason);
        }
        outboxRepository.save(event);
        refundExecutionService.recordFailure(refundNo, safeReason, finalFailure);
    }

    private TransactionTemplate transactionManager() {
        return new TransactionTemplate(transactionManager);
    }

    private String describe(RuntimeException ex) {
        return ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
    }
}
