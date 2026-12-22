package com.support.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.config.PromptLoader;
import com.support.agent.model.enums.Intent;
import com.support.agent.service.LlmClient;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class HybridIntentClassifierTest {

    @Mock
    private LlmClient llmClient;

    @Mock
    private PromptLoader promptLoader;

    private HybridIntentClassifier classifier;

    @BeforeEach
    void setUp() {
        classifier = new HybridIntentClassifier(llmClient, new RuleBasedRouter(), promptLoader, new ObjectMapper());
    }

    @Test
    void fallsBackToRulesWhenLlmUnavailable() {
        when(llmClient.available()).thenReturn(false);

        RoutingDecision decision = classifier.classify("我要退款，订单 ORD-2026001");

        assertThat(decision.intent()).isEqualTo(Intent.REFUND);
        assertThat(decision.reason()).startsWith("rule:");
        assertThat(decision.parallelIntents()).containsExactly(Intent.ORDER);
    }

    @Test
    void fallsBackToRulesWhenLlmReturnsEmpty() {
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("supervisor")).thenReturn("supervisor-prompt");
        when(llmClient.complete("SUPERVISOR", "supervisor-prompt", "退款什么时候到账？"))
                .thenReturn(Optional.empty());

        RoutingDecision decision = classifier.classify("退款什么时候到账？");

        assertThat(decision.intent()).isEqualTo(Intent.KNOWLEDGE);
        assertThat(decision.reason()).startsWith("rule:");
    }

    @Test
    void fallsBackToRulesWhenLlmReturnsInvalidJson() {
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("supervisor")).thenReturn("supervisor-prompt");
        when(llmClient.complete("SUPERVISOR", "supervisor-prompt", "帮我查一下物流 ORD-2026002"))
                .thenReturn(Optional.of("not a json"));

        RoutingDecision decision = classifier.classify("帮我查一下物流 ORD-2026002");

        assertThat(decision.intent()).isEqualTo(Intent.ORDER);
        assertThat(decision.reason()).startsWith("rule:");
    }

    @Test
    void fallsBackToRulesWhenLlmReturnsUnknownIntent() {
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("supervisor")).thenReturn("supervisor-prompt");
        when(llmClient.complete("SUPERVISOR", "supervisor-prompt", "转人工客服"))
                .thenReturn(Optional.of("{\"intent\":\"NOT_AN_INTENT\",\"confidence\":0.9}"));

        RoutingDecision decision = classifier.classify("转人工客服");

        assertThat(decision.intent()).isEqualTo(Intent.ESCALATION);
        assertThat(decision.reason()).startsWith("rule:");
    }

    @Test
    void parsesCodeFencedSupervisorJsonAndFiltersSensitiveSecondaries() {
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("supervisor")).thenReturn("supervisor-prompt");
        String output = "```json\n"
                + "{\"intent\":\"ORDER\",\"confidence\":1.7,\"reason\":\"order_lookup\","
                + "\"parallelIntents\":[\"KNOWLEDGE\",\"REFUND\",\"ESCALATION\",\"ORDER\",\"KNOWLEDGE\"]}\n"
                + "```";
        when(llmClient.complete("SUPERVISOR", "supervisor-prompt", "订单和政策一起问"))
                .thenReturn(Optional.of(output));

        RoutingDecision decision = classifier.classify("订单和政策一起问");

        assertThat(decision.intent()).isEqualTo(Intent.ORDER);
        assertThat(decision.confidence()).isEqualTo(1.0);
        assertThat(decision.reason()).isEqualTo("llm:order_lookup");
        assertThat(decision.parallelIntents()).containsExactly(Intent.KNOWLEDGE);
    }

    @Test
    void escalationPrimaryNeverFansOutToParallelIntents() {
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("supervisor")).thenReturn("supervisor-prompt");
        String output = "{\"intent\":\"ESCALATION\",\"confidence\":0.95,\"reason\":\"complaint\","
                + "\"parallelIntents\":[\"ORDER\",\"KNOWLEDGE\"]}";
        when(llmClient.complete("SUPERVISOR", "supervisor-prompt", "我要投诉"))
                .thenReturn(Optional.of(output));

        RoutingDecision decision = classifier.classify("我要投诉");

        assertThat(decision.intent()).isEqualTo(Intent.ESCALATION);
        assertThat(decision.parallelIntents()).isEmpty();
    }
}
