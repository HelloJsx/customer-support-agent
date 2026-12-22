package com.support.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.model.enums.Intent;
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
    void fallsBackToKnowledgeForGreeting() {
        RoutingDecision decision = router.route("你好");
        assertThat(decision.intent()).isEqualTo(Intent.KNOWLEDGE);
        assertThat(decision.confidence()).isEqualTo(0.3);
        assertThat(decision.reason()).isEqualTo("rule:fallback");
        assertThat(decision.parallelIntents()).isEmpty();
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
}
