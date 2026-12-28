package com.support.agent.evaluation;

import com.support.agent.model.enums.Intent;
import java.util.ArrayList;
import java.util.List;

/**
 * One evaluation case. Existing single-turn fields stay backward compatible; richer cases may
 * declare follow-up turns, expected facts, citation sources, refusal/clarification policy,
 * multi-turn slot expectations and an optional human reference answer used by the LLM judge.
 * Missing optional fields default to empty and mean "not asserted".
 */
public record EvaluationCase(
        String id,
        String message,
        Intent expectedIntent,
        String expectedTool,
        boolean expectApproval,
        List<String> followUpMessages,
        List<Intent> expectedTurnIntents,
        List<String> expectedAnswerContains,
        List<String> expectedAnswerNotContains,
        List<String> expectedCitationSources,
        Boolean expectCitations,
        Boolean expectClarification,
        Boolean expectRefusal,
        String expectedLastOrderNo,
        String category,
        String referenceAnswer) {

    public EvaluationCase {
        followUpMessages = followUpMessages == null ? List.of() : List.copyOf(followUpMessages);
        expectedTurnIntents = expectedTurnIntents == null ? List.of() : List.copyOf(expectedTurnIntents);
        expectedAnswerContains = expectedAnswerContains == null ? List.of() : List.copyOf(expectedAnswerContains);
        expectedAnswerNotContains = expectedAnswerNotContains == null
                ? List.of() : List.copyOf(expectedAnswerNotContains);
        expectedCitationSources = expectedCitationSources == null
                ? List.of() : List.copyOf(expectedCitationSources);
    }

    public List<String> turns() {
        List<String> turns = new ArrayList<>();
        turns.add(message);
        turns.addAll(followUpMessages);
        return List.copyOf(turns);
    }

    public boolean multiTurn() {
        return !followUpMessages.isEmpty();
    }
}
