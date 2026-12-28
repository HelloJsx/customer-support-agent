package com.support.agent.evaluation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.evaluation.EvaluationCaseResult;
import com.support.agent.model.dto.evaluation.EvaluationReport;
import com.support.agent.model.dto.evaluation.FeedbackCaseRequest;
import com.support.agent.model.dto.evaluation.FeedbackCaseView;
import com.support.agent.model.enums.EvaluationFeedbackSourceType;
import com.support.agent.model.enums.Intent;
import com.support.agent.repository.EvaluationFeedbackCaseRepository;
import com.support.agent.service.ConversationContextStore;
import com.support.agent.service.ConversationMemoryService;
import com.support.agent.service.TicketService;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "app.refund.outbox.enabled=false",
                "app.evaluation.dataset=classpath:evaluation/feedback-minimal-cases.jsonl"
        })
@ActiveProfiles("local")
class EvaluationFeedbackIntegrationTest {

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private TicketService ticketService;
    @Autowired
    private EvaluationFeedbackService feedbackService;
    @Autowired
    private EvaluationService evaluationService;
    @Autowired
    private EvaluationFeedbackCaseRepository feedbackCaseRepository;
    @Autowired
    private ConversationMemoryService conversationMemoryService;
    @Autowired
    private ConversationContextStore conversationContextStore;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final List<String> conversationIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        feedbackCaseRepository.deleteAll();
        jdbcTemplate.update("DELETE FROM outbox_events WHERE aggregate_key IN ("
                + "SELECT refund_no FROM refund_requests WHERE ticket_id IN ("
                + "SELECT id FROM tickets WHERE conversation_id LIKE 'fb-test-%'))");
        jdbcTemplate.update("DELETE FROM ticket_messages WHERE conversation_id LIKE 'fb-test-%'");
        jdbcTemplate.update("DELETE FROM agent_traces WHERE conversation_id LIKE 'fb-test-%'");
        jdbcTemplate.update("DELETE FROM llm_usage WHERE conversation_id LIKE 'fb-test-%'");
        jdbcTemplate.update("DELETE FROM refund_requests WHERE ticket_id IN ("
                + "SELECT id FROM tickets WHERE conversation_id LIKE 'fb-test-%')");
        jdbcTemplate.update("DELETE FROM approval_requests WHERE conversation_id LIKE 'fb-test-%'");
        jdbcTemplate.update("DELETE FROM tickets WHERE conversation_id LIKE 'fb-test-%'");
        jdbcTemplate.update("DELETE FROM conversations WHERE id LIKE 'fb-test-%'");
        for (String conversationId : conversationIds) {
            conversationMemoryService.clear(conversationId);
            conversationContextStore.clear(conversationId);
        }
        conversationIds.clear();
    }

    @Test
    void humanCorrectionBecomesSanitizedIdempotentFeedbackCaseEvaluatedWithDataset() {
        String conversationId = newConversationId();
        ChatResponse chat = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我的订单 ORD-2026001 到哪了？"));
        String ticketNo = chat.ticketNo();
        ticketService.takeover(ticketNo, "agent-1");
        ticketService.humanReply(ticketNo, "agent-1",
                "您好，订单 ORD-2026001 已签收。如需联系请拨打 13812345678 或发送邮件至 "
                        + "service@example.com，客户编号 CUST-001。");

        FeedbackCaseView view = feedbackService.createFromTicket(ticketNo, null, "admin");

        assertThat(view.caseId()).startsWith("FB-");
        assertThat(view.sourceType()).isEqualTo(EvaluationFeedbackSourceType.HUMAN_CORRECTION);
        assertThat(view.sourceTicketNo()).isEqualTo(ticketNo);
        assertThat(view.sourceConversationId()).isEqualTo(conversationId);
        assertThat(view.question()).contains("ORD-2026001");
        assertThat(view.referenceAnswer())
                .contains("[手机号]", "***@***", "CUST-***")
                .doesNotContain("13812345678", "service@example.com", "CUST-001");
        assertThat(view.failedAnswer()).isNotBlank();
        assertThat(view.expectedIntent()).isEqualTo(Intent.ORDER);
        assertThat(view.expectApproval()).isFalse();
        assertThat(view.category()).isEqualTo("feedback_human_correction");
        assertThat(view.createdBy()).isEqualTo("admin");
        assertThat(view.expectedAnswerContains()).isEmpty();

        FeedbackCaseView again = feedbackService.createFromTicket(ticketNo, null, "admin");
        assertThat(again.caseId()).isEqualTo(view.caseId());
        assertThat(feedbackCaseRepository.count()).isEqualTo(1);

        EvaluationReport report = evaluationService.run();

        assertThat(report.total()).isEqualTo(2);
        assertThat(report.cases()).extracting(EvaluationCaseResult::id)
                .containsExactlyInAnyOrder("MINI1", view.caseId());
        assertThat(report.passRate()).isEqualTo(1.0);
        assertThat(report.metadata().feedbackCaseCount()).isEqualTo(1);
        assertThat(report.metadata().datasetVersion()).startsWith("sha256:");
    }

    @Test
    void complaintTicketWithoutHumanReplyIsConvertedFromConversationAsEscalationCase() {
        String conversationId = newConversationId();
        ChatResponse chat = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我要投诉你们的服务"));
        String ticketNo = chat.ticketNo();

        FeedbackCaseView view = feedbackService.createFromConversation(conversationId, null, "service");

        assertThat(view.sourceType()).isEqualTo(EvaluationFeedbackSourceType.COMPLAINT);
        assertThat(view.sourceTicketNo()).isEqualTo(ticketNo);
        assertThat(view.question()).contains("投诉");
        assertThat(view.referenceAnswer()).isNull();
        assertThat(view.failedAnswer()).contains("人工客服");
        assertThat(view.expectedIntent()).isEqualTo(Intent.ESCALATION);
        assertThat(view.expectApproval()).isFalse();
        assertThat(view.category()).isEqualTo("feedback_complaint");
    }

    @Test
    void ticketConversionUsesMessagesOfThatTicketEvenWhenConversationHasOtherTickets() {
        String conversationId = newConversationId();
        ChatResponse orderChat = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我的订单 ORD-2026001 到哪了？"));
        String orderTicketNo = orderChat.ticketNo();
        ChatResponse complaintChat = orchestrator.chat(new ChatRequest(
                "CUST-001", conversationId, "我要投诉你们的服务"));
        String complaintTicketNo = complaintChat.ticketNo();
        assertThat(complaintTicketNo).isNotEqualTo(orderTicketNo);

        ticketService.takeover(orderTicketNo, "agent-1");
        ticketService.humanReply(orderTicketNo, "agent-1", "订单 ORD-2026001 已签收，请您放心。");
        ticketService.takeover(complaintTicketNo, "agent-2");
        ticketService.humanReply(complaintTicketNo, "agent-2", "您的投诉已登记，会尽快处理。");

        FeedbackCaseView view = feedbackService.createFromTicket(orderTicketNo, null, "admin");

        assertThat(view.sourceTicketNo()).isEqualTo(orderTicketNo);
        assertThat(view.question()).contains("ORD-2026001");
        assertThat(view.referenceAnswer()).contains("已签收").doesNotContain("投诉已登记");
        assertThat(view.expectedIntent()).isEqualTo(Intent.ORDER);
    }

    @Test
    void requestOverridesAreStoredSanitizedAndCaseCanBeListedAndDeleted() {
        String conversationId = newConversationId();
        orchestrator.chat(new ChatRequest("CUST-001", conversationId, "快递单号 ORD-2026002"));
        FeedbackCaseRequest request = new FeedbackCaseRequest(
                EvaluationFeedbackSourceType.THUMBS_DOWN,
                Intent.ORDER,
                "queryOrder",
                false,
                List.of("ORD-2026002", "YT9988776655"),
                List.of("CUST-002"),
                List.of("shipping-policy.md"),
                true,
                false,
                false,
                "thumbs_down",
                "参考回复：订单 ORD-2026002，联系电话 13900001111，客户 CUST-002。");

        FeedbackCaseView view = feedbackService.createFromConversation(conversationId, request, "admin");

        assertThat(view.sourceType()).isEqualTo(EvaluationFeedbackSourceType.THUMBS_DOWN);
        assertThat(view.expectedTool()).isEqualTo("queryOrder");
        assertThat(view.expectedAnswerContains()).containsExactly("ORD-2026002", "YT9988776655");
        assertThat(view.expectedAnswerNotContains()).containsExactly("CUST-002");
        assertThat(view.expectedCitationSources()).containsExactly("shipping-policy.md");
        assertThat(view.category()).isEqualTo("thumbs_down");
        assertThat(view.referenceAnswer())
                .contains("[手机号]", "CUST-***")
                .doesNotContain("13900001111", "CUST-002");
        assertThat(feedbackService.list()).extracting(FeedbackCaseView::caseId).contains(view.caseId());

        feedbackService.delete(view.caseId());

        assertThat(feedbackCaseRepository.findByCaseId(view.caseId())).isEmpty();
        assertThatThrownBy(() -> feedbackService.delete(view.caseId()))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
    }

    private String newConversationId() {
        String conversationId = "fb-test-" + UUID.randomUUID();
        conversationIds.add(conversationId);
        return conversationId;
    }
}
