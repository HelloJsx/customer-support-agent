package com.support.agent.model.entity;

import com.support.agent.model.enums.EvaluationFeedbackSourceType;
import com.support.agent.model.enums.Intent;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "evaluation_feedback_cases")
public class EvaluationFeedbackCase extends BaseEntity {

    @Column(name = "case_id", nullable = false, unique = true, length = 64)
    private String caseId;

    @Enumerated(EnumType.STRING)
    @Column(name = "source_type", nullable = false, length = 32)
    private EvaluationFeedbackSourceType sourceType;

    @Column(name = "source_key", nullable = false, unique = true, length = 200)
    private String sourceKey;

    @Column(name = "source_ticket_no", length = 64)
    private String sourceTicketNo;

    @Column(name = "source_conversation_id", length = 64)
    private String sourceConversationId;

    @Column(name = "anchor_message_id")
    private UUID anchorMessageId;

    @Column(name = "message", nullable = false, columnDefinition = "TEXT")
    private String message;

    @Column(name = "failed_answer", columnDefinition = "TEXT")
    private String failedAnswer;

    @Column(name = "reference_answer", columnDefinition = "TEXT")
    private String referenceAnswer;

    @Enumerated(EnumType.STRING)
    @Column(name = "expected_intent", nullable = false, length = 32)
    private Intent expectedIntent;

    @Column(name = "expected_tool", length = 128)
    private String expectedTool;

    @Column(name = "expect_approval", nullable = false)
    private boolean expectApproval;

    @Column(name = "expect_citations")
    private Boolean expectCitations;

    @Column(name = "expect_clarification")
    private Boolean expectClarification;

    @Column(name = "expect_refusal")
    private Boolean expectRefusal;

    @Column(name = "expected_answer_contains", columnDefinition = "TEXT")
    private String expectedAnswerContains;

    @Column(name = "expected_answer_not_contains", columnDefinition = "TEXT")
    private String expectedAnswerNotContains;

    @Column(name = "expected_citation_sources", columnDefinition = "TEXT")
    private String expectedCitationSources;

    @Column(name = "category", length = 64)
    private String category;

    @Column(name = "created_by", length = 64)
    private String createdBy;
}
