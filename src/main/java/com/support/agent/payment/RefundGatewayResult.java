package com.support.agent.payment;

public record RefundGatewayResult(
        boolean success,
        String externalRefundNo,
        String failureReason) {

    public static RefundGatewayResult success(String externalRefundNo) {
        return new RefundGatewayResult(true, externalRefundNo, null);
    }

    public static RefundGatewayResult failure(String reason) {
        return new RefundGatewayResult(false, null, reason);
    }
}
