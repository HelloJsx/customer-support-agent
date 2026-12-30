package com.support.agent.model.enums;

public enum OutboxStatus {
    NEW,
    PROCESSING,
    SENT,
    FAILED,
    /** Gateway outcome is unknown (timeout/lost response); confirm by query before retrying. */
    PENDING_CONFIRMATION,
    /** Gateway outcome cannot be confirmed automatically; pause auto-resend and reconcile manually. */
    MANUAL_RECONCILIATION
}
