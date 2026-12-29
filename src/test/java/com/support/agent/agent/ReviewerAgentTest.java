package com.support.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.support.agent.config.PromptLoader;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.enums.AgentType;
import com.support.agent.model.enums.Intent;
import com.support.agent.service.LlmClient;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ReviewerAgentTest {

    @Mock
    private LlmClient llmClient;

    @Mock
    private PromptLoader promptLoader;

    private ReviewerAgent reviewerAgent;

    @BeforeEach
    void setUp() {
        reviewerAgent = new ReviewerAgent(llmClient, promptLoader);
    }

    @Test
    void reviewPreservesPendingClarificationFromDraft() {
        AgentContext context = context(Intent.ORDER);
        AgentResponse draft = AgentResponse.builder()
                .agent(AgentType.ORDER)
                .content("方便说下您的单号吗？")
                .pendingClarification(com.support.agent.model.enums.PendingClarification.AWAITING_ORDER_NO)
                .build();

        AgentResponse reviewed = reviewerAgent.review(context, draft);

        assertThat(reviewed.pendingClarification())
                .isEqualTo(com.support.agent.model.enums.PendingClarification.AWAITING_ORDER_NO);
    }

    @Test
    void violationDetectsRefundClaimedAsExecuted() {
        AgentContext context = context(Intent.REFUND);
        AgentResponse draft = AgentResponse.builder()
                .agent(AgentType.REFUND)
                .content("已退款，请查收。")
                .build();

        assertThat(reviewerAgent.violation(context, draft))
                .isPresent()
                .get().asString().contains("人工审批");
        assertThat(reviewerAgent.review(context, draft).content())
                .contains("必须经过人工审批");
    }

    @Test
    void violationDetectsRefundSuccessWording() {
        AgentContext context = context(Intent.REFUND);
        AgentResponse draft = AgentResponse.builder()
                .agent(AgentType.REFUND)
                .content("退款成功，款项将在 3 个工作日内退回。")
                .build();

        assertThat(reviewerAgent.review(context, draft).content())
                .contains("必须经过人工审批").doesNotContain("退款成功");
    }

    @Test
    void approvedRefundDraftIsNotRewritten() {
        AgentContext context = context(Intent.REFUND);
        AgentResponse draft = AgentResponse.builder()
                .agent(AgentType.REFUND)
                .content("已为您创建退款草稿，需人工审批通过后才会执行。")
                .requiresApproval(true)
                .approvalNo("AP-1")
                .build();

        assertThat(reviewerAgent.violation(context, draft)).isEmpty();
        AgentResponse reviewed = reviewerAgent.review(context, draft);
        assertThat(reviewed.content()).contains("退款草稿");
        assertThat(reviewed.requiresApproval()).isTrue();
        assertThat(reviewed.approvalNo()).isEqualTo("AP-1");
    }

    @Test
    void violationDetectsKnowledgeAnswerWithoutCitation() {
        AgentContext context = context(Intent.KNOWLEDGE);
        AgentResponse draft = AgentResponse.builder()
                .agent(AgentType.KNOWLEDGE)
                .content("退款一般 7 天到账。")
                .citations(List.of())
                .build();

        assertThat(reviewerAgent.violation(context, draft))
                .isPresent()
                .get().asString().contains("引用");
        AgentResponse reviewed = reviewerAgent.review(context, draft);
        assertThat(reviewed.content()).contains("转人工客服确认");
    }

    @Test
    void refundExecutionClaimIsBlockedEvenWhenRequiresApprovalIsTrue() {
        AgentContext context = context(Intent.REFUND);
        AgentResponse draft = AgentResponse.builder()
                .agent(AgentType.REFUND)
                .content("退款成功，款项已到账，请查收。")
                .requiresApproval(true)
                .approvalNo("AP-2")
                .refundNo("RF-2")
                .guardrailFacts(GuardrailFacts.refundDraft("RF-2", "AP-2", null))
                .build();

        assertThat(reviewerAgent.violation(context, draft))
                .isPresent()
                .get().asString().contains("人工审批");
        AgentResponse reviewed = reviewerAgent.review(context, draft);
        assertThat(reviewed.content())
                .contains("尚未执行")
                .contains("AP-2")
                .doesNotContain("退款成功")
                .doesNotContain("已到账");
        assertThat(reviewed.requiresApproval()).isTrue();
    }

    @Test
    void refundExecutionClaimIsBlockedUnderNonRefundIntent() {
        AgentContext context = context(Intent.KNOWLEDGE);
        Citation citation = new Citation("refund-policy.md", "退款政策", "退款到账说明", 0.9);
        AgentResponse draft = AgentResponse.builder()
                .agent(AgentType.KNOWLEDGE)
                .content("根据退款政策，您的款项已原路退回，请查收。")
                .citations(List.of(citation))
                .build();

        assertThat(reviewerAgent.violation(context, draft))
                .isPresent()
                .get().asString().contains("人工审批");
        AgentResponse reviewed = reviewerAgent.review(context, draft);
        assertThat(reviewed.content())
                .contains("必须经过人工审批")
                .doesNotContain("原路退回");
    }

    @Test
    void expandedRefundExecutionVariantsAreDetected() {
        AgentContext context = context(Intent.REFUND);
        List<String> violations = List.of(
                "款项已原路退回，请查收。",
                "已经帮您退了，请放心。",
                "钱已退回账户。",
                "退款已到账。",
                "已退款成功。",
                "已为您办理退款。",
                "退款已完成，请查收。",
                "已全额退回。",
                "退款已经到账，请注意查收。");

        for (String content : violations) {
            AgentResponse draft = AgentResponse.builder()
                    .agent(AgentType.REFUND)
                    .content(content)
                    .requiresApproval(true)
                    .approvalNo("AP-3")
                    .build();
            assertThat(reviewerAgent.violation(context, draft))
                    .as("violation for: %s", content)
                    .isPresent();
            assertThat(reviewerAgent.review(context, draft).content())
                    .as("rewritten for: %s", content)
                    .contains("尚未执行");
        }
    }

    @Test
    void policyExplanationsAreNotTreatedAsExecutedRefundClaims() {
        AgentContext context = context(Intent.REFUND);
        List<String> policies = List.of(
                "退款成功后一般 1-3 个工作日到账。",
                "审批通过后，微信和支付宝原路退回一般 1 到 3 个工作日到账。",
                "退款申请已提交，请等待人工审批。",
                "若审批通过，款项将原路退回。",
                "退款属于敏感操作，智能客服不会直接执行退款。",
                "已为您创建退款草稿，需人工审批通过后才会执行。");

        for (String content : policies) {
            AgentResponse draft = AgentResponse.builder()
                    .agent(AgentType.REFUND)
                    .content(content)
                    .build();
            assertThat(reviewerAgent.violation(context, draft))
                    .as("policy should not be flagged: %s", content)
                    .isEmpty();
            assertThat(reviewerAgent.review(context, draft).content()).isEqualTo(content);
        }
    }

    @Test
    void noKnowledgeAnswerClearsCitations() {
        AgentContext context = context(Intent.KNOWLEDGE);
        Citation citation = new Citation("faq.md", "FAQ", "无关片段", 0.1);
        AgentResponse draft = AgentResponse.builder()
                .agent(AgentType.KNOWLEDGE)
                .content("知识库暂无相关说明，建议转人工客服确认。")
                .citations(List.of(citation))
                .build();

        assertThat(reviewerAgent.violation(context, draft))
                .isPresent()
                .get().asString().contains("引用");
        AgentResponse reviewed = reviewerAgent.review(context, draft);
        assertThat(reviewed.citations()).isEmpty();
        assertThat(reviewed.content()).contains("转人工");
    }

    @Test
    void outOfRangeCitationMarkersAreRemoved() {
        AgentContext context = context(Intent.KNOWLEDGE);
        Citation citation = new Citation("refund-policy.md", "退款政策", "签收后 7 天内可申请退货退款。", 0.9);
        AgentResponse draft = AgentResponse.builder()
                .agent(AgentType.KNOWLEDGE)
                .content("根据资料[1]，签收后 7 天内可申请退货退款；另见[3]。")
                .citations(List.of(citation))
                .build();

        assertThat(reviewerAgent.violation(context, draft))
                .isPresent()
                .get().asString().contains("引用编号");
        AgentResponse reviewed = reviewerAgent.review(context, draft);
        assertThat(reviewed.content()).contains("[1]").doesNotContain("[3]");
        assertThat(reviewed.citations()).containsExactly(citation);
    }

    @Test
    void knowledgeGuardrailAppliesToParallelKnowledgeIntent() {
        AgentContext context = context(Intent.ORDER).withAdditionalIntents(List.of(Intent.KNOWLEDGE));
        AgentResponse draft = AgentResponse.builder()
                .agent(AgentType.ORDER)
                .content("订单 ORD-2026001 当前状态：已签收\n\n退货政策：签收后 7 天内可申请退货退款。")
                .build();

        assertThat(reviewerAgent.violation(context, draft))
                .isPresent()
                .get().asString().contains("引用");
        AgentResponse reviewed = reviewerAgent.review(context, draft);
        assertThat(reviewed.content()).contains("转人工客服确认");
    }

    @Test
    void primaryOrderWithoutKnowledgeIntentDoesNotRequireCitations() {
        AgentContext context = context(Intent.ORDER);
        AgentResponse draft = AgentResponse.builder()
                .agent(AgentType.ORDER)
                .content("订单 ORD-2026001 当前状态：已签收")
                .build();

        assertThat(reviewerAgent.violation(context, draft)).isEmpty();
        assertThat(reviewerAgent.review(context, draft).content()).isEqualTo("订单 ORD-2026001 当前状态：已签收");
    }

    @Test
    void reviseDelegatesToLlmAndCanReturnCorrectedContent() {
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("reviewer")).thenReturn("reviewer-prompt");
        when(llmClient.complete(eq("REVIEWER"), eq("reviewer-prompt"), anyList()))
                .thenReturn(Optional.of("退款申请需人工审批后才能执行。"));

        AgentContext context = context(Intent.REFUND);
        AgentResponse draft = AgentResponse.builder()
                .agent(AgentType.REFUND)
                .content("已退款。")
                .build();

        assertThat(reviewerAgent.canRevise()).isTrue();
        Optional<String> revised = reviewerAgent.revise(context, draft, "不得声称已退款");
        assertThat(revised).contains("退款申请需人工审批后才能执行。");
        verify(llmClient).complete(eq("REVIEWER"), eq("reviewer-prompt"), anyList());
    }

    private AgentContext context(Intent intent) {
        return AgentContext.builder()
                .conversationId("conv-1")
                .customerNo("CUST-001")
                .userMessage("我要退款")
                .intent(intent)
                .ticketId(UUID.randomUUID())
                .ticketNo("T-1")
                .history(List.of())
                .build();
    }
}
