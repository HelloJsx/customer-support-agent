package com.support.agent.model.dto.evaluation;

import com.support.agent.model.enums.EvaluationFeedbackSourceType;
import com.support.agent.model.enums.Intent;
import java.util.List;

/**
 * Optional overrides when converting a conversation/ticket failure sample into an evaluation case.
 * All fields may be omitted for a one-click conversion using inferred defaults.
 */
public record FeedbackCaseRequest(
        EvaluationFeedbackSourceType sourceType,
        Intent expectedIntent,
        String expectedTool,
        Boolean expectApproval,
        List<String> expectedAnswerContains,
        List<String> expectedAnswerNotContains,
        List<String> expectedCitationSources,
        Boolean expectCitations,
        Boolean expectClarification,
        Boolean expectRefusal,
        String category,
        String referenceAnswer) {
}
