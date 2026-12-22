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
