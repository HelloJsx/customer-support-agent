package com.support.agent.payment;

/**
 * Raised by a gateway when the execution outcome is unknown (for example a timeout or a lost
 * response). The caller must confirm the outcome via {@link RefundGateway#query(RefundGatewayRequest)}
 * using the original idempotency key instead of treating it as a definite failure.
 */
public class RefundGatewayUnknownResultException extends RuntimeException {

    public RefundGatewayUnknownResultException(String message) {
        super(message);
    }

    public RefundGatewayUnknownResultException(String message, Throwable cause) {
        super(message, cause);
    }
}
