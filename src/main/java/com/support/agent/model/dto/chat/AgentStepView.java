package com.support.agent.model.dto.chat;

import com.support.agent.model.entity.AgentTrace;
import com.support.agent.model.enums.AgentType;
import java.time.Instant;

public record AgentStepView(
        int stepNo,
        int turnNo,
        AgentType agent,
        String action,
        String inputSummary,
        String outputSummary,
        String decision,
        long latencyMs,
        Instant createdAt) {

    public static AgentStepView from(AgentTrace trace) {
        return new AgentStepView(
                trace.getStepNo(),
                trace.getTurnNo(),
                trace.getAgent(),
                trace.getAction(),
                trace.getInputSummary(),
                trace.getOutputSummary(),
                trace.getDecision(),
                trace.getLatencyMs() == null ? 0L : trace.getLatencyMs(),
                trace.getCreatedAt());
    }
}
