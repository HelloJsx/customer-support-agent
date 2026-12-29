package com.support.agent.agent;

import com.support.agent.model.enums.Intent;
import java.util.List;

/**
 * Routing outcome shared by the deterministic router and the LLM supervisor. Structured fields
 * ({@code domainScores}, {@code contextCarried}, {@code source}) carry the routing rationale so
 * callers never have to parse the human-readable {@code reason} text.
 */
public record RoutingDecision(
        Intent intent,
        double confidence,
        String reason,
        List<Intent> parallelIntents,
        DomainScores domainScores,
        boolean contextCarried,
        Source source) {

    public RoutingDecision {
        parallelIntents = parallelIntents == null ? List.of() : List.copyOf(parallelIntents);
        domainScores = domainScores == null ? DomainScores.none() : domainScores;
        source = source == null ? Source.RULE : source;
    }

    public RoutingDecision(Intent intent, double confidence, String reason) {
        this(intent, confidence, reason, List.of(), DomainScores.none(), false, Source.RULE);
    }

    public RoutingDecision(Intent intent, double confidence, String reason, List<Intent> parallelIntents) {
        this(intent, confidence, reason, parallelIntents, DomainScores.none(), false, Source.RULE);
    }

    public enum Source {
        RULE,
        LLM
    }

    /** Per-domain keyword scores computed by {@link RuleBasedRouter}. */
    public record DomainScores(int escalation, int refund, int order, int knowledge) {

        public static DomainScores none() {
            return new DomainScores(0, 0, 0, 0);
        }

        public int positiveDomains() {
            int count = 0;
            if (escalation > 0) {
                count++;
            }
            if (refund > 0) {
                count++;
            }
            if (order > 0) {
                count++;
            }
            if (knowledge > 0) {
                count++;
            }
            return count;
        }
    }
}
