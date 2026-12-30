package com.support.agent.agent;

import com.support.agent.common.async.AsyncContextPropagation;
import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.AgentProperties;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.enums.Intent;
import com.support.agent.service.LlmUsageService;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Dispatches the primary specialist and any read-only secondary specialists concurrently. Only
 * ORDER and KNOWLEDGE may run as secondaries; sensitive REFUND / ESCALATION work is always tied to
 * the primary intent. The primary response leads the merged answer, and secondary failures or
 * timeouts degrade gracefully so they never block the primary reply.
 */
@Slf4j
@Component
public class ParallelAgentDispatcher {

    private static final Set<Intent> READ_ONLY_SECONDARIES = EnumSet.of(Intent.ORDER, Intent.KNOWLEDGE);

    private final AgentProperties agentProperties;
    private final LlmUsageService llmUsageService;
    private final TraceSpans traceSpans;
    private final ExecutorService executor = AsyncContextPropagation.newVirtualThreadExecutor();

    @Autowired
    public ParallelAgentDispatcher(AgentProperties agentProperties, LlmUsageService llmUsageService,
                                   TraceSpans traceSpans) {
        this.agentProperties = agentProperties;
        this.llmUsageService = llmUsageService;
        this.traceSpans = traceSpans;
    }

    /** Convenience constructor for tests and direct instantiation (tracing disabled). */
    public ParallelAgentDispatcher(AgentProperties agentProperties, LlmUsageService llmUsageService) {
        this(agentProperties, llmUsageService, TraceSpans.noop());
    }

    public DispatchOutcome dispatch(Intent primaryIntent, List<Intent> parallelIntents,
                                    AgentContext context, Map<Intent, SupportAgent> agents) {
        SupportAgent primaryAgent = resolve(agents, primaryIntent);
        List<Intent> secondaries = normalize(primaryIntent, parallelIntents);
        if (!agentProperties.isParallelAgentsEnabled() || secondaries.isEmpty()) {
            long started = System.currentTimeMillis();
            AgentResponse response = primaryAgent.handle(context);
            AgentRun run = new AgentRun(primaryIntent, response, System.currentTimeMillis() - started, false);
            return new DispatchOutcome(response, List.of(run), false);
        }

        AgentContext workerContext = context.withoutTokenSink();
        long timeoutNanos = Math.max(0L, agentProperties.getParallelAgentTimeout().toNanos());
        long deadlineNanos = System.nanoTime() + timeoutNanos;
        List<AgentRun> runs = new ArrayList<>();
        if (isWriteIntent(primaryIntent)) {
            // Refund / escalation may write inside the caller's transaction; keep the primary
            // on this thread and run read-only secondaries alongside it.
            List<Future<AgentRun>> secondaryFutures = submitSecondaries(
                    executor, secondaries, workerContext, agents);
            runs.add(runPrimary(primaryIntent, primaryAgent, workerContext));
            runs.addAll(collectSecondaries(secondaries, secondaryFutures, deadlineNanos, timeoutNanos));
        } else {
            Future<AgentRun> primaryFuture = executor.submit(traceSpans.wrapContext(
                    llmUsageService.wrap(() -> runPrimary(primaryIntent, primaryAgent, workerContext))));
            List<Future<AgentRun>> secondaryFutures = submitSecondaries(
                    executor, secondaries, workerContext, agents);
            runs.add(awaitPrimary(primaryFuture));
            runs.addAll(collectSecondaries(secondaries, secondaryFutures, deadlineNanos, timeoutNanos));
        }
        MergedResult merged = merge(runs);
        return new DispatchOutcome(merged.response(), List.copyOf(runs), true, merged.effectiveIntents());
    }

    private List<Intent> normalize(Intent primary, List<Intent> parallelIntents) {
        if (parallelIntents == null || parallelIntents.isEmpty()
                || primary == Intent.ESCALATION || primary == Intent.UNKNOWN) {
            return List.of();
        }
        LinkedHashSet<Intent> result = new LinkedHashSet<>();
        for (Intent candidate : parallelIntents) {
            if (candidate != null && candidate != primary && READ_ONLY_SECONDARIES.contains(candidate)) {
                result.add(candidate);
            }
        }
        return List.copyOf(result);
    }

    private boolean isWriteIntent(Intent intent) {
        return intent == Intent.REFUND || intent == Intent.ESCALATION;
    }

    private SupportAgent resolve(Map<Intent, SupportAgent> agents, Intent intent) {
        SupportAgent agent = agents.get(intent);
        if (agent == null) {
            agent = agents.get(Intent.UNKNOWN);
        }
        if (agent == null) {
            throw new IllegalStateException("No agent registered for intent " + intent);
        }
        return agent;
    }

    private List<Future<AgentRun>> submitSecondaries(ExecutorService executor, List<Intent> secondaries,
                                                     AgentContext context, Map<Intent, SupportAgent> agents) {
        List<Future<AgentRun>> futures = new ArrayList<>(secondaries.size());
        for (Intent secondary : secondaries) {
            SupportAgent agent = resolve(agents, secondary);
            futures.add(executor.submit(traceSpans.wrapContext(llmUsageService.wrap(
                    () -> runSecondary(secondary, agent, context)))));
        }
        return futures;
    }

    private AgentRun runPrimary(Intent intent, SupportAgent agent, AgentContext context) {
        long started = System.currentTimeMillis();
        AgentResponse response = agent.handle(context.forIntent(intent));
        return new AgentRun(intent, response, System.currentTimeMillis() - started, false);
    }

    private AgentRun runSecondary(Intent intent, SupportAgent agent, AgentContext context) {
        long started = System.currentTimeMillis();
        try {
            AgentResponse response = agent.handle(context.forIntent(intent));
            return new AgentRun(intent, response, System.currentTimeMillis() - started, false);
        } catch (Exception ex) {
            log.warn("Parallel secondary agent '{}' failed: {}", intent, ex.getMessage());
            return new AgentRun(intent, null, System.currentTimeMillis() - started, true);
        }
    }

    private AgentRun awaitPrimary(Future<AgentRun> future) {
        try {
            return future.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Parallel dispatch interrupted", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Primary agent failed: " + cause.getMessage(), cause);
        }
    }

    private List<AgentRun> collectSecondaries(List<Intent> secondaries, List<Future<AgentRun>> futures,
                                              long deadlineNanos, long timeoutNanos) {
        List<AgentRun> runs = new ArrayList<>(secondaries.size());
        for (int i = 0; i < secondaries.size(); i++) {
            Intent intent = secondaries.get(i);
            Future<AgentRun> future = futures.get(i);
            try {
                if (future.isDone()) {
                    runs.add(future.get());
                    continue;
                }
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0) {
                    future.cancel(true);
                    log.warn("Parallel secondary agent '{}' timed out after {}ms", intent, timeoutNanos / 1_000_000);
                    runs.add(new AgentRun(intent, null, timeoutNanos / 1_000_000, true));
                    continue;
                }
                runs.add(future.get(remaining, TimeUnit.NANOSECONDS));
            } catch (TimeoutException ex) {
                future.cancel(true);
                log.warn("Parallel secondary agent '{}' timed out after {}ms", intent, timeoutNanos / 1_000_000);
                runs.add(new AgentRun(intent, null, timeoutNanos / 1_000_000, true));
            } catch (CancellationException ex) {
                runs.add(new AgentRun(intent, null, 0L, true));
            } catch (ExecutionException ex) {
                log.warn("Parallel secondary agent '{}' failed: {}", intent, ex.getMessage());
                runs.add(new AgentRun(intent, null, 0L, true));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                futures.forEach(pending -> pending.cancel(true));
                throw new IllegalStateException("Parallel dispatch interrupted", ex);
            }
        }
        return runs;
    }

    private MergedResult merge(List<AgentRun> runs) {
        AgentRun primaryRun = runs.get(0);
        AgentResponse primary = primaryRun.response();
        if (primary == null) {
            throw new IllegalStateException("Primary agent produced no response");
        }
        List<String> paragraphs = new ArrayList<>();
        Set<String> seenParagraphs = new LinkedHashSet<>();
        appendUniqueParagraphs(primary.content(), paragraphs, seenParagraphs);

        LinkedHashSet<Citation> citations = new LinkedHashSet<>(primary.citations());
        LinkedHashSet<String> toolsUsed = new LinkedHashSet<>(primary.toolsUsed());
        boolean requiresApproval = primary.requiresApproval();
        String approvalNo = primary.approvalNo();
        String refundNo = primary.refundNo();
        GuardrailFacts facts = primary.guardrailFacts();
        com.support.agent.model.enums.PendingClarification pendingClarification =
                primary.pendingClarification();
        java.math.BigDecimal pendingRefundAmount = primary.pendingRefundAmount();
        LinkedHashSet<Intent> effectiveIntents = new LinkedHashSet<>();
        if (primaryRun.intent() != null) {
            effectiveIntents.add(primaryRun.intent());
        }

        for (int i = 1; i < runs.size(); i++) {
            AgentRun run = runs.get(i);
            AgentResponse extra = run.response();
            if (extra == null) {
                continue;
            }
            boolean skipContent = run.intent() == Intent.KNOWLEDGE
                    && extra.citations().isEmpty()
                    && KnowledgeAnswerText.claimsNoKnowledge(extra.content());
            citations.addAll(extra.citations());
            toolsUsed.addAll(extra.toolsUsed());
            requiresApproval = requiresApproval || extra.requiresApproval();
            if (approvalNo == null) {
                approvalNo = extra.approvalNo();
            }
            if (refundNo == null) {
                refundNo = extra.refundNo();
            }
            facts = facts.merge(extra.guardrailFacts());
            if (pendingClarification == null) {
                pendingClarification = extra.pendingClarification();
            }
            if (!skipContent) {
                appendUniqueParagraphs(extra.content(), paragraphs, seenParagraphs);
                if (run.intent() != null && (StringUtils.hasText(extra.content())
                        || !extra.citations().isEmpty())) {
                    effectiveIntents.add(run.intent());
                }
            }
        }

        AgentResponse response = AgentResponse.builder()
                .agent(primary.agent())
                .content(String.join("\n\n", paragraphs))
                .citations(new ArrayList<>(citations))
                .requiresApproval(requiresApproval)
                .approvalNo(approvalNo)
                .refundNo(refundNo)
                .toolsUsed(new ArrayList<>(toolsUsed))
                .guardrailFacts(facts)
                .pendingClarification(pendingClarification)
                .pendingRefundAmount(pendingRefundAmount)
                .build();
        return new MergedResult(response, List.copyOf(effectiveIntents));
    }

    /**
     * Appends non-duplicate paragraphs from the response content, preserving the original order.
     * Whitespace-normalized paragraph keys prevent the same text being repeated by multiple agents.
     */
    private void appendUniqueParagraphs(String content, List<String> paragraphs, Set<String> seen) {
        if (!StringUtils.hasText(content)) {
            return;
        }
        for (String raw : content.trim().split("\\n\\s*\\n")) {
            String paragraph = raw.trim();
            if (!StringUtils.hasText(paragraph)) {
                continue;
            }
            String key = paragraph.replaceAll("\\s+", " ");
            if (seen.add(key)) {
                paragraphs.add(paragraph);
            }
        }
    }

    private record MergedResult(AgentResponse response, List<Intent> effectiveIntents) {
    }

    public record DispatchOutcome(AgentResponse response, List<AgentRun> runs, boolean parallel,
                                  List<Intent> effectiveIntents) {

        public DispatchOutcome {
            runs = runs == null ? List.of() : List.copyOf(runs);
            effectiveIntents = effectiveIntents == null ? List.of() : List.copyOf(effectiveIntents);
        }

        public DispatchOutcome(AgentResponse response, List<AgentRun> runs, boolean parallel) {
            this(response, runs, parallel, runs == null ? List.of() : runs.stream()
                    .filter(run -> run.response() != null)
                    .map(AgentRun::intent)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList());
        }
    }

    public record AgentRun(Intent intent, AgentResponse response, long latencyMs, boolean failed) {
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
