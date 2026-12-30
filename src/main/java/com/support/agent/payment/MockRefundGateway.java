package com.support.agent.payment;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Deterministic local refund gateway used by the default profile and tests. The idempotency key is
 * preserved so repeated executions for the same refund return the same external reference.
 */
@Component
@ConditionalOnProperty(prefix = "app.refund", name = "gateway", havingValue = "mock", matchIfMissing = true)
public class MockRefundGateway implements RefundGateway {

    private static final Logger log = LoggerFactory.getLogger(MockRefundGateway.class);

    private final ConcurrentMap<String, String> externalRefs = new ConcurrentHashMap<>();

    @Override
    public RefundGatewayResult execute(RefundGatewayRequest request) {
        String externalRefundNo = externalRefs.computeIfAbsent(
                request.idempotencyKey(), key -> "MOCK-" + request.refundNo());
        log.info("Mock refund executed: refundNo={}, orderNo={}, amount={} {}, externalRefundNo={}",
                request.refundNo(), request.orderNo(), request.amount(), request.currency(), externalRefundNo);
        return RefundGatewayResult.success(externalRefundNo);
    }

    @Override
    public Optional<RefundGatewayResult> query(RefundGatewayRequest request) {
        String externalRefundNo = externalRefs.get(request.idempotencyKey());
        return externalRefundNo == null
                ? Optional.empty()
                : Optional.of(RefundGatewayResult.success(externalRefundNo));
    }

    @Override
    public boolean supportsQuery() {
        return true;
    }

    @Override
    public boolean supportsIdempotentRetry() {
        return true;
    }
}
