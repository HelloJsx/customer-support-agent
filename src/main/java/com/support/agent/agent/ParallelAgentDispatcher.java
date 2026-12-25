package com.support.agent.agent;

import com.support.agent.config.AgentProperties;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.enums.Intent;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
@RequiredArgsConstructor
public class ParallelAgentDispatcher {

    private static final Set<Intent> READ_ONLY_SECONDARIES = EnumSet.of(Intent.ORDER, Intent.KNOWLEDGE);

    private final AgentProperties agentProperties;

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
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        long timeoutNanos = Math.max(0L, agentProperties.getParallelAgentTimeout().toNanos());
        long deadlineNanos = System.nanoTime() + timeoutNanos;
        List<AgentRun> runs = new ArrayList<>();
        try {
            if (isWriteIntent(primaryIntent)) {
                // Refund / escalation may write inside the caller's transaction; keep the primary
                // on this thread and run read-only secondaries alongside it.
                List<Future<AgentRun>> secondaryFutures = submitSecondaries(
                        executor, secondaries, workerContext, agents);
                runs.add(runPrimary(primaryIntent, primaryAgent, workerContext));
                runs.addAll(collectSecondaries(secondaries, secondaryFutures, deadlineNanos, timeoutNanos));
            } else {
                Future<AgentRun> primaryFuture = executor.submit(
                        () -> runPrimary(primaryIntent, primaryAgent, workerContext));
                List<Future<AgentRun>> secondaryFutures = submitSecondaries(
                        executor, secondaries, workerContext, agents);
                runs.add(awaitPrimary(primaryFuture));
                runs.addAll(collectSecondaries(secondaries, secondaryFutures, deadlineNanos, timeoutNanos));
            }
            return new DispatchOutcome(merge(runs), List.copyOf(runs), true);
        } finally {
            executor.shutdownNow();
        }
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
            futures.add(executor.submit(() -> runSecondary(secondary, agent, context)));
        }
        return futures;
    }

    private AgentRun runPrimary(Intent intent, SupportAgent agent, AgentContext context) {
        long started = System.currentTimeMillis();
        AgentResponse response = agent.handle(context);
        return new AgentRun(intent, response, System.currentTimeMillis() - started, false);
    }

    private AgentRun runSecondary(Intent intent, SupportAgent agent, AgentContext context) {
        long started = System.currentTimeMillis();
        try {
            AgentResponse response = agent.handle(context);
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

    private AgentResponse merge(List<AgentRun> runs) {
        AgentResponse primary = runs.get(0).response();
        if (primary == null) {
            throw new IllegalStateException("Primary agent produced no response");
        }
        StringBuilder content = new StringBuilder(primary.content() == null ? "" : primary.content().trim());
        LinkedHashSet<Citation> citations = new LinkedHashSet<>(primary.citations());
        LinkedHashSet<String> toolsUsed = new LinkedHashSet<>(primary.toolsUsed());
        boolean requiresApproval = primary.requiresApproval();
        String approvalNo = primary.approvalNo();
        String refundNo = primary.refundNo();
        GuardrailFacts facts = primary.guardrailFacts();

        for (int i = 1; i < runs.size(); i++) {
            AgentResponse extra = runs.get(i).response();
            if (extra == null) {
                continue;
            }
            if (StringUtils.hasText(extra.content())) {
                if (content.length() > 0) {
                    content.append("\n\n");
                }
                content.append(extra.content());
            }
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
        }

        return AgentResponse.builder()
                .agent(primary.agent())
                .content(content.toString())
                .citations(new ArrayList<>(citations))
                .requiresApproval(requiresApproval)
                .approvalNo(approvalNo)
                .refundNo(refundNo)
                .toolsUsed(new ArrayList<>(toolsUsed))
                .guardrailFacts(facts)
                .build();
    }

    public record DispatchOutcome(AgentResponse response, List<AgentRun> runs, boolean parallel) {

        public DispatchOutcome {
            runs = runs == null ? List.of() : List.copyOf(runs);
        }
    }

    public record AgentRun(Intent intent, AgentResponse response, long latencyMs, boolean failed) {
    }
}
