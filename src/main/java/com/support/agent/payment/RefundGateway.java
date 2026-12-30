package com.support.agent.payment;

import java.util.Optional;

/**
 * Anti-corruption boundary for refund execution. The default implementation is a local mock; a
 * real payment channel adapter can be plugged in via configuration without touching the approval
 * or outbox state machine.
 */
public interface RefundGateway {

    RefundGatewayResult execute(RefundGatewayRequest request);

    /**
     * Looks up a previous execution by its original idempotency key when the execute response was
     * lost. Returns empty when the channel cannot confirm the outcome.
     */
    default Optional<RefundGatewayResult> query(RefundGatewayRequest request) {
        return Optional.empty();
    }

    /** Whether {@link #query(RefundGatewayRequest)} can confirm an unknown execution outcome. */
    default boolean supportsQuery() {
        return false;
    }

    /** Whether re-sending execute with the same idempotency key is safe after an unknown outcome. */
    default boolean supportsIdempotentRetry() {
        return false;
    }
}
