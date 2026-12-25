package com.support.agent.common.exception;

/**
 * Raised when a ticket state transition is rejected by the state machine. It is distinguished
 * from ordinary business rejections so write-path failures are not swallowed as normal replies.
 */
public class TicketTransitionException extends BusinessException {

    public TicketTransitionException(String message) {
        super(ErrorCode.INVALID_STATE, message);
    }
}
