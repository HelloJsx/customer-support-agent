package com.support.agent.model.dto.evaluation;

import com.support.agent.model.enums.Intent;

public record EvaluationCaseResult(
        String id,
        String message,
        Intent expectedIntent,
        Intent actualIntent,
        double confidence,
        boolean intentPassed,
        String expectedTool,
        boolean toolInvoked,
        boolean expectApproval,
        boolean approvalRequested,
        boolean passed,
        String answerPreview,
        String category,
        boolean multiTurn,
        int turnCount,
        boolean factsPassed,
        boolean citationHitPassed,
        boolean citationFaithfulnessPassed,
        boolean guardrailPassed,
        boolean policyPassed,
        boolean multiTurnPassed,
        Boolean judgePassed,
        Double judgeScore,
        String judgeReason) {
}
