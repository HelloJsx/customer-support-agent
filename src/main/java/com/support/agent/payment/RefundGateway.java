package com.support.agent.payment;

/**
 * Anti-corruption boundary for refund execution. The default implementation is a local mock; a
 * real payment channel adapter can be plugged in via configuration without touching the approval
 * or outbox state machine.
 */
public interface RefundGateway {

    RefundGatewayResult execute(RefundGatewayRequest request);
}
