package com.support.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.PendingClarification;
import org.junit.jupiter.api.Test;

class RuleBasedRouterTest {

    private final RuleBasedRouter router = new RuleBasedRouter();

    @Test
    void routesExplicitRefundToRefundAgent() {
        RoutingDecision decision = router.route("我要退款，订单 ORD-2026001");
        assertThat(decision.intent()).isEqualTo(Intent.REFUND);
        assertThat(decision.confidence()).isGreaterThan(0.5);
        assertThat(decision.parallelIntents()).containsExactly(Intent.ORDER);
    }

    @Test
    void routesRefundPolicyQuestionToKnowledgeAgent() {
        RoutingDecision decision = router.route("退款政策是什么？");
        assertThat(decision.intent()).isEqualTo(Intent.KNOWLEDGE);
        assertThat(decision.parallelIntents()).isEmpty();
    }

    @Test
    void routesHowToApplyRefundQuestionToKnowledgeAgent() {
        RoutingDecision decision = router.route("怎么申请退款");
        assertThat(decision.intent()).isEqualTo(Intent.KNOWLEDGE);
    }

    @Test
    void explicitRefundActionWithHowToDetailStillRoutesToRefundAgent() {
        RoutingDecision decision = router.route("我想退款，流程是什么？");
        assertThat(decision.intent()).isEqualTo(Intent.REFUND);
    }

    @Test
    void routesLogisticsQuestionToOrderAgent() {
        RoutingDecision decision = router.route("帮我查一下物流 ORD-2026002");
        assertThat(decision.intent()).isEqualTo(Intent.ORDER);
    }

    @Test
    void routesPolicyQuestionToKnowledgeAgent() {
        RoutingDecision decision = router.route("你们的退货政策是什么？");
        assertThat(decision.intent()).isEqualTo(Intent.KNOWLEDGE);
    }

    @Test
    void routesRefundTimingQuestionToKnowledgeAgent() {
        RoutingDecision decision = router.route("退款什么时候到账？");
        assertThat(decision.intent()).isEqualTo(Intent.KNOWLEDGE);
    }

    @Test
    void routesHumanRequestToEscalation() {
        RoutingDecision decision = router.route("转人工客服");
        assertThat(decision.intent()).isEqualTo(Intent.ESCALATION);
    }

    @Test
    void fallsBackToUnknownWhenNoIntentMatches() {
        RoutingDecision decision = router.route("你好");
        assertThat(decision.intent()).isEqualTo(Intent.UNKNOWN);
        assertThat(decision.confidence()).isEqualTo(0.3);
        assertThat(decision.reason()).isEqualTo("rule:fallback");
        assertThat(decision.parallelIntents()).isEmpty();
    }

    @Test
    void questionsMentioningHumanReviewAreNotTreatedAsEscalation() {
        RoutingDecision approvalQuestion = router.route("人工审批要多久？");
        assertThat(approvalQuestion.intent()).isEqualTo(Intent.KNOWLEDGE);

        RoutingDecision reviewStatus = router.route("人工审核中");
        assertThat(reviewStatus.intent()).isEqualTo(Intent.UNKNOWN);
    }

    @Test
    void colloquialRefundRequestsAreRoutedToRefund() {
        assertThat(router.route("帮我退了吧").intent()).isEqualTo(Intent.REFUND);
        assertThat(router.route("不想要了").intent()).isEqualTo(Intent.REFUND);
        assertThat(router.route("帮我退掉").intent()).isEqualTo(Intent.REFUND);
    }

    @Test
    void routesMixedOrderAndPolicyQuestionWithKnowledgeSecondary() {
        RoutingDecision decision = router.route("订单 ORD-2026001 到哪了？退货政策是什么？");
        assertThat(decision.intent()).isEqualTo(Intent.ORDER);
        assertThat(decision.parallelIntents()).containsExactly(Intent.KNOWLEDGE);
        assertThat(decision.reason()).contains("parallel=KNOWLEDGE");
    }

    @Test
    void escalationNeverFansOutToSecondaryIntents() {
        RoutingDecision decision = router.route("我要投诉，订单 ORD-2026001 的退货政策是什么？");
        assertThat(decision.intent()).isEqualTo(Intent.ESCALATION);
        assertThat(decision.parallelIntents()).isEmpty();
        assertThat(decision.reason()).doesNotContain("parallel=");
    }

    @Test
    void pendingRefundClarificationKeepsRefundIntentForOrderNumberReply() {
        ConversationContextState state = ConversationContextState.empty()
                .withLastIntent(Intent.REFUND)
                .withPendingClarification(PendingClarification.AWAITING_REFUND_ORDER_NO);

        RoutingDecision decision = router.route("ORD-2026001", state);

        assertThat(decision.intent()).isEqualTo(Intent.REFUND);
        assertThat(decision.confidence()).isLessThan(0.9);
        assertThat(decision.reason()).startsWith("rule:context=");
    }

    @Test
    void pendingRefundAmountClarificationKeepsRefundIntentForAmountReply() {
        ConversationContextState state = ConversationContextState.empty()
                .withLastIntent(Intent.REFUND)
                .withLastOrderNo("ORD-2026001")
                .withPendingClarification(PendingClarification.AWAITING_REFUND_AMOUNT);

        RoutingDecision decision = router.route("30 元", state);

        assertThat(decision.intent()).isEqualTo(Intent.REFUND);
        assertThat(decision.reason()).startsWith("rule:context=pending_refund_amount");
        assertThat(decision.contextCarried()).isTrue();
    }

    @Test
    void pendingOrderClarificationKeepsOrderIntentForOrderNumberReply() {
        ConversationContextState state = ConversationContextState.empty()
                .withLastIntent(Intent.ORDER)
                .withPendingClarification(PendingClarification.AWAITING_ORDER_NO);

        RoutingDecision decision = router.route("ORD-2026001", state);

        assertThat(decision.intent()).isEqualTo(Intent.ORDER);
        assertThat(decision.reason()).startsWith("rule:context=");
    }

    @Test
    void exposesStructuredDomainScoresAndContextFlag() {
        RoutingDecision direct = router.route("我要退款，订单 ORD-2026001");
        assertThat(direct.source()).isEqualTo(RoutingDecision.Source.RULE);
        assertThat(direct.contextCarried()).isFalse();
        assertThat(direct.domainScores().refund()).isPositive();
        assertThat(direct.domainScores().order()).isPositive();
        assertThat(direct.domainScores().positiveDomains()).isEqualTo(2);

        ConversationContextState state = ConversationContextState.empty()
                .withLastIntent(Intent.REFUND)
                .withPendingClarification(PendingClarification.AWAITING_REFUND_ORDER_NO);
        RoutingDecision contextual = router.route("ORD-2026001", state);
        assertThat(contextual.contextCarried()).isTrue();
        assertThat(contextual.domainScores().positiveDomains()).isEqualTo(1);
    }

    @Test
    void explicitNewRequestOverridesPendingClarification() {
        ConversationContextState state = ConversationContextState.empty()
                .withLastIntent(Intent.REFUND)
                .withPendingClarification(PendingClarification.AWAITING_REFUND_ORDER_NO);

        RoutingDecision decision = router.route("帮我查一下物流 ORD-2026001", state);

        assertThat(decision.intent()).isEqualTo(Intent.ORDER);
        assertThat(decision.reason()).startsWith("rule:escalation=");
    }
}
