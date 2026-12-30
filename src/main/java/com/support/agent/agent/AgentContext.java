package com.support.agent.agent;

import com.support.agent.agent.loop.ToolInvocationCollector.ToolInvocation;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.PendingClarification;
import dev.langchain4j.data.message.ChatMessage;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import lombok.Builder;
import lombok.Getter;

/**
 * Shared state passed through the agent pipeline. Immutable by design: each agent returns an
 * {@link AgentResponse} and the orchestrator owns persistence.
 */
@Getter
@Builder
public class AgentContext {

    private final String conversationId;
    private final String customerNo;
    private final String userMessage;
    private final String lastOrderNo;
    private final PendingClarification pendingClarification;
    private final BigDecimal pendingRefundAmount;
    private final Intent intent;
    private final double confidence;
    private final String routingReason;
    private final UUID ticketId;
    private final String ticketNo;
    private final List<ChatMessage> history;
    private final Consumer<String> tokenSink;
    private final Consumer<String> progressSink;
    private final Long streamDeadlineNanos;
    private final List<ToolInvocation> toolInvocationSink;
    private final List<Intent> additionalIntents;

    /** Returns a copy with token streaming disabled, used by agents running in parallel workers. */
    public AgentContext withoutTokenSink() {
        return AgentContext.builder()
                .conversationId(conversationId)
                .customerNo(customerNo)
                .userMessage(userMessage)
                .lastOrderNo(lastOrderNo)
                .pendingClarification(pendingClarification)
                .pendingRefundAmount(pendingRefundAmount)
                .intent(intent)
                .confidence(confidence)
                .routingReason(routingReason)
                .ticketId(ticketId)
                .ticketNo(ticketNo)
                .history(history)
                .tokenSink(null)
                .progressSink(null)
                .streamDeadlineNanos(streamDeadlineNanos)
                .toolInvocationSink(toolInvocationSink)
                .additionalIntents(additionalIntents)
                .build();
    }

    /** Returns a copy carrying any additional intents that contributed to this turn's response. */
    public AgentContext withAdditionalIntents(List<Intent> intents) {
        if (intents == null || intents.isEmpty()) {
            return this;
        }
        List<Intent> filtered = intents.stream()
                .filter(candidate -> candidate != null && candidate != intent)
                .distinct()
                .toList();
        if (filtered.isEmpty()) {
            return this;
        }
        return AgentContext.builder()
                .conversationId(conversationId)
                .customerNo(customerNo)
                .userMessage(userMessage)
                .lastOrderNo(lastOrderNo)
                .pendingClarification(pendingClarification)
                .pendingRefundAmount(pendingRefundAmount)
                .intent(intent)
                .confidence(confidence)
                .routingReason(routingReason)
                .ticketId(ticketId)
                .ticketNo(ticketNo)
                .history(history)
                .tokenSink(tokenSink)
                .progressSink(progressSink)
                .streamDeadlineNanos(streamDeadlineNanos)
                .toolInvocationSink(toolInvocationSink)
                .additionalIntents(filtered)
                .build();
    }

    /** Returns a copy targeting another intent, used for parallel worker attribution. */
    public AgentContext forIntent(Intent targetIntent) {
        if (targetIntent == null || targetIntent == intent) {
            return this;
        }
        return AgentContext.builder()
                .conversationId(conversationId)
                .customerNo(customerNo)
                .userMessage(userMessage)
                .lastOrderNo(lastOrderNo)
                .pendingClarification(pendingClarification)
                .pendingRefundAmount(pendingRefundAmount)
                .intent(targetIntent)
                .confidence(confidence)
                .routingReason(routingReason)
                .ticketId(ticketId)
                .ticketNo(ticketNo)
                .history(history)
                .tokenSink(tokenSink)
                .progressSink(progressSink)
                .streamDeadlineNanos(streamDeadlineNanos)
                .toolInvocationSink(toolInvocationSink)
                .additionalIntents(additionalIntents)
                .build();
    }

    public boolean hasIntent(Intent target) {
        return intent == target || (additionalIntents != null && additionalIntents.contains(target));
    }

    /** Tool invocations actually executed by any tool loop in this request. */
    public List<ToolInvocation> capturedToolInvocations() {
        return toolInvocationSink == null ? List.of() : List.copyOf(toolInvocationSink);
    }

    public void captureToolInvocations(List<ToolInvocation> invocations) {
        if (toolInvocationSink != null && invocations != null && !invocations.isEmpty()) {
            toolInvocationSink.addAll(invocations);
        }
    }
}
