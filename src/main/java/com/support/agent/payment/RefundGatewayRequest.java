package com.support.agent.payment;

import java.math.BigDecimal;

public record RefundGatewayRequest(
        String refundNo,
        String orderNo,
        String customerNo,
        BigDecimal amount,
        String currency,
        String reason,
        String idempotencyKey) {
}
