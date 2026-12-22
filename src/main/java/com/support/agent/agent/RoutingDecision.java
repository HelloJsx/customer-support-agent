package com.support.agent.agent;

import com.support.agent.model.enums.Intent;
import java.util.List;

public record RoutingDecision(Intent intent, double confidence, String reason, List<Intent> parallelIntents) {

    public RoutingDecision {
        parallelIntents = parallelIntents == null ? List.of() : List.copyOf(parallelIntents);
    }

    public RoutingDecision(Intent intent, double confidence, String reason) {
        this(intent, confidence, reason, List.of());
    }
}
