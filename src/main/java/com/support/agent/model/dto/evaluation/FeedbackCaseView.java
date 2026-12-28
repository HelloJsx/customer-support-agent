package com.support.agent.model.dto.evaluation;

import com.support.agent.model.enums.EvaluationFeedbackSourceType;
import com.support.agent.model.enums.Intent;
import java.time.Instant;
import java.util.List;

public record FeedbackCaseView(
        String caseId,
        EvaluationFeedbackSourceType sourceType,
        String sourceTicketNo,
        String sourceConversationId,
        String question,
        String failedAnswer,
        String referenceAnswer,
        Intent expectedIntent,
        String expectedTool,
        boolean expectApproval,
        List<String> expectedAnswerContains,
        List<String> expectedAnswerNotContains,
        List<String> expectedCitationSources,
        Boolean expectCitations,
        Boolean expectClarification,
        Boolean expectRefusal,
        String category,
        String createdBy,
        Instant createdAt) {
}
