package com.support.agent.common.exception;

/**
 * Expected business rejection of a refund request (ineligible order, cancelled order, order not
 * found, or cross-customer access). Unlike ticket state conflicts, these do not indicate a broken
 * write transaction and are safe to surface as a normal reply.
 */
public class RefundRejectionException extends BusinessException {

    private RefundRejectionException(ErrorCode errorCode, String message) {
        super(errorCode, message);
    }

    public static RefundRejectionException ineligible(String message) {
        return new RefundRejectionException(ErrorCode.INVALID_STATE, message);
    }

    public static RefundRejectionException notFound(String message) {
        return new RefundRejectionException(ErrorCode.NOT_FOUND, message);
    }
}
