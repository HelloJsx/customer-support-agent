package com.support.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.support.agent.agent.ParallelAgentDispatcher.AgentRun;
import com.support.agent.agent.ParallelAgentDispatcher.DispatchOutcome;
import com.support.agent.config.AgentProperties;
import com.support.agent.config.AiProperties;
import com.support.agent.repository.LlmUsageRepository;
import com.support.agent.service.LlmUsageService;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.enums.AgentType;
import com.support.agent.model.enums.Intent;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class ParallelAgentDispatcherTest {

    @Test
    void runsPrimaryWriteAgentOnCallerThreadAndReadOnlySecondariesConcurrently() {
        AgentProperties properties = new AgentProperties();
        properties.setParallelAgentTimeout(Duration.ofSeconds(5));
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties, newUsageService());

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
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties, newUsageService());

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
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties, newUsageService());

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
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties, newUsageService());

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
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties, newUsageService());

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

    @Test
    void unmatchedKnowledgeSecondaryIsOmittedFromMergedAnswer() {
        AgentProperties properties = new AgentProperties();
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties, newUsageService());

        Map<Intent, SupportAgent> agents = new EnumMap<>(Intent.class);
        agents.put(Intent.ORDER, context -> AgentResponse.builder()
                .agent(AgentType.ORDER)
                .content("订单 ORD-2026001 当前状态：已签收")
                .toolsUsed(List.of("queryOrder(ORD-2026001)"))
                .build());
        agents.put(Intent.KNOWLEDGE, context -> AgentResponse.builder()
                .agent(AgentType.KNOWLEDGE)
                .content("抱歉，我暂时没有在知识库中找到与您问题直接相关的资料。"
                        + "您可以补充更多细节，或回复“转人工”由人工客服协助。")
                .toolsUsed(List.of("knowledgeSearch"))
                .build());
        AgentContext context = AgentContext.builder().userMessage("订单和规则").build();

        DispatchOutcome outcome = dispatcher.dispatch(
                Intent.ORDER, List.of(Intent.KNOWLEDGE), context, agents);

        assertThat(outcome.parallel()).isTrue();
        assertThat(outcome.response().content()).isEqualTo("订单 ORD-2026001 当前状态：已签收");
        assertThat(outcome.response().toolsUsed())
                .containsExactly("queryOrder(ORD-2026001)", "knowledgeSearch");
        assertThat(outcome.effectiveIntents()).containsExactly(Intent.ORDER);
    }

    @Test
    void duplicateParagraphsFromSecondaryAreMergedOnlyOnce() {
        AgentProperties properties = new AgentProperties();
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties, newUsageService());
        Citation citation = new Citation("refund-policy.md", "退款政策", "签收后 7 天内可申请退货退款。", 0.9);

        Map<Intent, SupportAgent> agents = new EnumMap<>(Intent.class);
        agents.put(Intent.ORDER, context -> AgentResponse.builder()
                .agent(AgentType.ORDER)
                .content("订单 ORD-2026001 当前状态：已签收\n\n共 1 件商品")
                .build());
        agents.put(Intent.KNOWLEDGE, context -> AgentResponse.builder()
                .agent(AgentType.KNOWLEDGE)
                .content("订单 ORD-2026001 当前状态：已签收\n\n退货政策：签收后 7 天内可申请。")
                .citations(List.of(citation))
                .build());
        AgentContext context = AgentContext.builder().userMessage("订单和政策").build();

        DispatchOutcome outcome = dispatcher.dispatch(
                Intent.ORDER, List.of(Intent.KNOWLEDGE), context, agents);

        assertThat(outcome.response().content()).isEqualTo(
                "订单 ORD-2026001 当前状态：已签收\n\n共 1 件商品\n\n退货政策：签收后 7 天内可申请。");
        assertThat(outcome.response().citations()).containsExactly(citation);
        assertThat(outcome.effectiveIntents()).containsExactly(Intent.ORDER, Intent.KNOWLEDGE);
    }

    @Test
    void workerThreadsInheritMdcTraceIdAndSecurityContext() {
        AgentProperties properties = new AgentProperties();
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties, newUsageService());

        Set<String> traceIds = ConcurrentHashMap.newKeySet();
        Set<String> principals = ConcurrentHashMap.newKeySet();
        Map<Intent, SupportAgent> agents = new EnumMap<>(Intent.class);
        agents.put(Intent.ORDER, context -> {
            traceIds.add(String.valueOf(MDC.get("traceId")));
            var authentication = SecurityContextHolder.getContext().getAuthentication();
            principals.add(authentication == null ? "<none>" : authentication.getName());
            return AgentResponse.builder().agent(AgentType.ORDER).content("订单信息").build();
        });
        agents.put(Intent.KNOWLEDGE, context -> {
            traceIds.add(String.valueOf(MDC.get("traceId")));
            var authentication = SecurityContextHolder.getContext().getAuthentication();
            principals.add(authentication == null ? "<none>" : authentication.getName());
            return AgentResponse.builder().agent(AgentType.KNOWLEDGE).content("政策说明").build();
        });
        AgentContext context = AgentContext.builder().userMessage("订单和政策").build();

        MDC.put("traceId", "trace-p12");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("customer", "n/a", List.of()));
        try {
            DispatchOutcome outcome = dispatcher.dispatch(
                    Intent.ORDER, List.of(Intent.KNOWLEDGE), context, agents);

            assertThat(outcome.parallel()).isTrue();
            assertThat(traceIds).containsExactly("trace-p12");
            assertThat(principals).containsExactly("customer");
            assertThat(MDC.get("traceId")).isEqualTo("trace-p12");
            assertThat(SecurityContextHolder.getContext().getAuthentication().getName()).isEqualTo("customer");
        } finally {
            MDC.clear();
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void workerContextPreservesHistoryUserMessageAndSlots() {
        AgentProperties properties = new AgentProperties();
        ParallelAgentDispatcher dispatcher = new ParallelAgentDispatcher(properties, newUsageService());

        Map<Intent, SupportAgent> agents = new EnumMap<>(Intent.class);
        agents.put(Intent.ORDER, context -> AgentResponse.builder()
                .agent(AgentType.ORDER)
                .content("订单信息 | " + context.getUserMessage() + " | " + context.getLastOrderNo()
                        + " | " + context.getHistory().size())
                .build());
        agents.put(Intent.KNOWLEDGE, context -> AgentResponse.builder()
                .agent(AgentType.KNOWLEDGE)
                .content("政策说明 | " + context.getUserMessage() + " | " + context.getLastOrderNo()
                        + " | " + context.getHistory().size())
                .citations(List.of(new Citation("faq.md", "FAQ", "snippet", 0.9)))
                .build());
        AgentContext context = AgentContext.builder()
                .userMessage("订单和政策")
                .lastOrderNo("ORD-2026001")
                .history(List.of(dev.langchain4j.data.message.UserMessage.from("订单和政策")))
                .build();

        DispatchOutcome outcome = dispatcher.dispatch(
                Intent.ORDER, List.of(Intent.KNOWLEDGE), context, agents);

        assertThat(outcome.response().content())
                .contains("订单信息 | 订单和政策 | ORD-2026001 | 1")
                .contains("政策说明 | 订单和政策 | ORD-2026001 | 1");
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(2, TimeUnit.SECONDS);
        } catch (Exception ex) {
            throw new IllegalStateException("Concurrent agents did not reach the barrier", ex);
        }
    }

    private static LlmUsageService newUsageService() {
        return new LlmUsageService(mock(LlmUsageRepository.class), new AiProperties());
    }
}
