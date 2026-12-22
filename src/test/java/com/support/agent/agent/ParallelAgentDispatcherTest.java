package com.support.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.agent.ParallelAgentDispatcher.AgentRun;
import com.support.agent.agent.ParallelAgentDispatcher.DispatchOutcome;
import com.support.agent.config.AgentProperties;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.enums.AgentType;
import com.support.agent.model.enums.Intent;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class ParallelAgentDispatcherTest {

    @Test
    void runsPrimaryWriteAgentOnCallerThreadAndReadOnlySecondariesConcurrently() {
        AgentProperties properties = new AgentProperties();
        properties.setParallelAgentTimeout(Duration.ofSeconds(5));
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties);

        CyclicBarrier barrier = new CyclicBarrier(3);
        Citation shared = new Citation("shared.md", "Shared", "shared snippet", 0.9);
        Citation orderOnly = new Citation("order.md", "Order", "order snippet", 0.8);
        Citation knowledgeOnly = new Citation("knowledge.md", "Knowledge", "knowledge snippet", 0.7);
        Thread caller = Thread.currentThread();
        AtomicBoolean primaryOnCaller = new AtomicBoolean(false);
        AtomicBoolean secondariesSawNoTokenSink = new AtomicBoolean(true);

        Map<Intent, SupportAgent> agents = new EnumMap<>(Intent.class);
        agents.put(Intent.REFUND, context -> {
            primaryOnCaller.set(Thread.currentThread() == caller);
            await(barrier);
            return AgentResponse.builder()
                    .agent(AgentType.REFUND)
                    .content("退款草稿已创建")
                    .citations(List.of(shared))
                    .requiresApproval(true)
                    .approvalNo("AP-1")
                    .refundNo("RF-1")
                    .toolsUsed(List.of("draftRefund(ORD-2026001)"))
                    .build();
        });
        agents.put(Intent.ORDER, context -> {
            if (context.getTokenSink() != null) {
                secondariesSawNoTokenSink.set(false);
            }
            await(barrier);
            return AgentResponse.builder()
                    .agent(AgentType.ORDER)
                    .content("订单信息")
                    .citations(List.of(shared, orderOnly))
                    .toolsUsed(List.of("queryOrder(ORD-2026001)"))
                    .build();
        });
        agents.put(Intent.KNOWLEDGE, context -> {
            if (context.getTokenSink() != null) {
                secondariesSawNoTokenSink.set(false);
            }
            await(barrier);
            return AgentResponse.builder()
                    .agent(AgentType.KNOWLEDGE)
                    .content("政策说明")
                    .citations(List.of(orderOnly, knowledgeOnly))
                    .toolsUsed(List.of("knowledgeSearch"))
                    .build();
        });

        AgentContext context = AgentContext.builder()
                .userMessage("查订单并咨询退货政策")
                .tokenSink(delta -> { })
                .build();

        long started = System.nanoTime();
        DispatchOutcome outcome = dispatcher.dispatch(
                Intent.REFUND, List.of(Intent.ORDER, Intent.KNOWLEDGE), context, agents);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(outcome.parallel()).isTrue();
        assertThat(primaryOnCaller).isTrue();
        assertThat(secondariesSawNoTokenSink).isTrue();
        assertThat(elapsedMs).isLessThan(1800L);
        assertThat(outcome.runs()).extracting(AgentRun::intent)
                .containsExactly(Intent.REFUND, Intent.ORDER, Intent.KNOWLEDGE);
        assertThat(outcome.runs()).allMatch(run -> !run.failed() && run.response() != null);

        AgentResponse merged = outcome.response();
        assertThat(merged.agent()).isEqualTo(AgentType.REFUND);
        assertThat(merged.content()).isEqualTo("退款草稿已创建\n\n订单信息\n\n政策说明");
        assertThat(merged.toolsUsed()).containsExactly(
                "draftRefund(ORD-2026001)", "queryOrder(ORD-2026001)", "knowledgeSearch");
        assertThat(merged.citations()).containsExactly(shared, orderOnly, knowledgeOnly);
        assertThat(merged.requiresApproval()).isTrue();
        assertThat(merged.approvalNo()).isEqualTo("AP-1");
        assertThat(merged.refundNo()).isEqualTo("RF-1");
    }

    @Test
    void secondaryFailureAndTimeoutDegradeWithoutBlockingPrimary() {
        AgentProperties properties = new AgentProperties();
        properties.setParallelAgentTimeout(Duration.ofMillis(150));
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties);

        Citation primaryCitation = new Citation("refund.md", "Refund", "refund snippet", 0.9);
        Map<Intent, SupportAgent> agents = new EnumMap<>(Intent.class);
        agents.put(Intent.REFUND, context -> AgentResponse.builder()
                .agent(AgentType.REFUND)
                .content("退款草稿已创建")
                .citations(List.of(primaryCitation))
                .requiresApproval(true)
                .approvalNo("AP-2")
                .refundNo("RF-2")
                .toolsUsed(List.of("draftRefund(ORD-2026001)"))
                .build());
        agents.put(Intent.ORDER, context -> {
            throw new RuntimeException("order backend down");
        });
        agents.put(Intent.KNOWLEDGE, context -> {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", ex);
            }
            return AgentResponse.builder()
                    .agent(AgentType.KNOWLEDGE)
                    .content("never returned in time")
                    .build();
        });

        AgentContext context = AgentContext.builder().userMessage("退款并查订单和政策").build();

        long started = System.nanoTime();
        DispatchOutcome outcome = dispatcher.dispatch(
                Intent.REFUND, List.of(Intent.ORDER, Intent.KNOWLEDGE), context, agents);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(outcome.parallel()).isTrue();
        assertThat(elapsedMs).isLessThan(1500L);
        assertThat(outcome.runs()).hasSize(3);
        assertThat(outcome.runs().get(0).failed()).isFalse();
        assertThat(outcome.runs().get(1).failed()).isTrue();
        assertThat(outcome.runs().get(1).response()).isNull();
        assertThat(outcome.runs().get(2).failed()).isTrue();
        assertThat(outcome.runs().get(2).response()).isNull();

        AgentResponse merged = outcome.response();
        assertThat(merged.agent()).isEqualTo(AgentType.REFUND);
        assertThat(merged.content()).isEqualTo("退款草稿已创建");
        assertThat(merged.citations()).containsExactly(primaryCitation);
        assertThat(merged.toolsUsed()).containsExactly("draftRefund(ORD-2026001)");
        assertThat(merged.requiresApproval()).isTrue();
        assertThat(merged.approvalNo()).isEqualTo("AP-2");
        assertThat(merged.refundNo()).isEqualTo("RF-2");
    }

    @Test
    void disabledParallelExecutionRunsOnlyPrimaryWithOriginalContext() {
        AgentProperties properties = new AgentProperties();
        properties.setParallelAgentsEnabled(false);
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties);

        AtomicBoolean sawTokenSink = new AtomicBoolean(false);
        Map<Intent, SupportAgent> agents = new EnumMap<>(Intent.class);
        agents.put(Intent.ORDER, context -> {
            sawTokenSink.set(context.getTokenSink() != null);
            return AgentResponse.builder()
                    .agent(AgentType.ORDER)
                    .content("订单信息")
                    .toolsUsed(List.of("queryOrder(ORD-2026001)"))
                    .build();
        });
        agents.put(Intent.KNOWLEDGE, context -> {
            throw new AssertionError("secondary agent should not run when parallel is disabled");
        });

        Consumer<String> sink = delta -> { };
        AgentContext context = AgentContext.builder()
                .userMessage("订单 ORD-2026001 到哪了？退货政策是什么？")
                .tokenSink(sink)
                .build();
        DispatchOutcome outcome = dispatcher.dispatch(
                Intent.ORDER, List.of(Intent.KNOWLEDGE), context, agents);

        assertThat(outcome.parallel()).isFalse();
        assertThat(outcome.runs()).hasSize(1);
        assertThat(outcome.runs().get(0).intent()).isEqualTo(Intent.ORDER);
        assertThat(sawTokenSink).isTrue();
        assertThat(outcome.response().content()).isEqualTo("订单信息");
    }

    @Test
    void escalationPrimaryHasNoParallelSecondaries() {
        AgentProperties properties = new AgentProperties();
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties);

        Map<Intent, SupportAgent> agents = new EnumMap<>(Intent.class);
        agents.put(Intent.ESCALATION, context -> AgentResponse.builder()
                .agent(AgentType.ESCALATION)
                .content("已转人工")
                .toolsUsed(List.of("escalateTicket(T-1)"))
                .build());
        agents.put(Intent.ORDER, context -> {
            throw new AssertionError("escalation must never fan out");
        });
        agents.put(Intent.KNOWLEDGE, context -> {
            throw new AssertionError("escalation must never fan out");
        });

        AgentContext context = AgentContext.builder().userMessage("我要投诉订单").build();
        DispatchOutcome outcome = dispatcher.dispatch(
                Intent.ESCALATION, List.of(Intent.ORDER, Intent.KNOWLEDGE), context, agents);

        assertThat(outcome.parallel()).isFalse();
        assertThat(outcome.runs()).hasSize(1);
        assertThat(outcome.response().agent()).isEqualTo(AgentType.ESCALATION);
    }

    @Test
    void sensitiveAndDuplicateIntentsAreFilteredFromSecondaries() {
        AgentProperties properties = new AgentProperties();
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties);

        Map<Intent, SupportAgent> agents = new EnumMap<>(Intent.class);
        agents.put(Intent.ORDER, context -> AgentResponse.builder()
                .agent(AgentType.ORDER)
                .content("订单信息")
                .build());
        agents.put(Intent.KNOWLEDGE, context -> AgentResponse.builder()
                .agent(AgentType.KNOWLEDGE)
                .content("政策说明")
                .build());
        agents.put(Intent.REFUND, context -> {
            throw new AssertionError("refund must never run as a secondary");
        });

        AgentContext context = AgentContext.builder().userMessage("订单和退货政策").build();
        DispatchOutcome outcome = dispatcher.dispatch(
                Intent.ORDER, List.of(Intent.REFUND, Intent.ORDER, Intent.KNOWLEDGE, Intent.KNOWLEDGE),
                context, agents);

        assertThat(outcome.parallel()).isTrue();
        assertThat(outcome.runs()).extracting(AgentRun::intent)
                .containsExactly(Intent.ORDER, Intent.KNOWLEDGE);
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(2, TimeUnit.SECONDS);
        } catch (Exception ex) {
            throw new IllegalStateException("Concurrent agents did not reach the barrier", ex);
        }
    }
}
