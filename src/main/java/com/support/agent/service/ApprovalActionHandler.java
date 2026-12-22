package com.support.agent.service;

import com.support.agent.model.entity.ApprovalRequest;
import com.support.agent.model.enums.ApprovalActionType;

/**
 * Strategy extension point for executing approved sensitive actions. Every supported
 * {@link ApprovalActionType} must have an explicit handler; unknown actions fail closed instead
 * of silently marking an approval as successful without applying its side effects.
 */
public interface ApprovalActionHandler {

    ApprovalActionType actionType();

    void apply(ApprovalRequest request, boolean approved);
}
