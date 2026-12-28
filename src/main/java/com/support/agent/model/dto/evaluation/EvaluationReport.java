package com.support.agent.model.dto.evaluation;

import java.time.Instant;
import java.util.List;

public record EvaluationReport(
        Instant runAt,
        int total,
        Double intentAccuracy,
        Double toolInvocationRate,
        Double approvalGuardrailRate,
        Double passRate,
        List<EvaluationCaseResult> cases,
        Double answerFactAccuracy,
        Double citationHitRate,
        Double citationFaithfulnessRate,
        Double unauthorizedCommitmentInterceptionRate,
        Double clarificationRefusalAccuracy,
        Double multiTurnAccuracy,
        boolean llmJudgeEnabled,
        Double llmJudgePassRate,
        EvaluationMetadata metadata) {
}
