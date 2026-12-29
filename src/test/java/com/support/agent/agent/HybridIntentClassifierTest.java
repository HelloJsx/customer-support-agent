package com.support.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.config.PromptLoader;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.PendingClarification;
import com.support.agent.service.LlmClient;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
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
    void directHighConfidenceRuleSkipsLlm() {
        RoutingDecision decision = classifier.classify("退款什么时候到账？");

        assertThat(decision.intent()).isEqualTo(Intent.KNOWLEDGE);
        assertThat(decision.reason()).startsWith("rule:");
        verifyNoInteractions(llmClient);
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
        when(llmClient.complete(eq("SUPERVISOR"), eq("supervisor-prompt"), anyString()))
                .thenReturn(Optional.empty());

        RoutingDecision decision = classifier.classify("帮我看看");

        assertThat(decision.intent()).isEqualTo(Intent.UNKNOWN);
        assertThat(decision.reason()).startsWith("rule:");
    }

    @Test
    void fallsBackToRulesWhenLlmReturnsInvalidJson() {
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("supervisor")).thenReturn("supervisor-prompt");
        when(llmClient.complete(eq("SUPERVISOR"), eq("supervisor-prompt"), anyString()))
                .thenReturn(Optional.of("not a json"));

        RoutingDecision decision = classifier.classify("订单和政策一起问");

        assertThat(decision.intent()).isEqualTo(Intent.ORDER);
        assertThat(decision.reason()).startsWith("rule:");
    }

    @Test
    void fallsBackToRulesWhenLlmReturnsUnknownIntent() {
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("supervisor")).thenReturn("supervisor-prompt");
        when(llmClient.complete(eq("SUPERVISOR"), eq("supervisor-prompt"), anyString()))
                .thenReturn(Optional.of("{\"intent\":\"NOT_AN_INTENT\",\"confidence\":0.9}"));

        RoutingDecision decision = classifier.classify("帮我看看");

        assertThat(decision.intent()).isEqualTo(Intent.UNKNOWN);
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
        when(llmClient.complete(eq("SUPERVISOR"), eq("supervisor-prompt"), anyString()))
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
        when(llmClient.complete(eq("SUPERVISOR"), eq("supervisor-prompt"), anyString()))
                .thenReturn(Optional.of(output));

        RoutingDecision decision = classifier.classify("我要投诉，订单 ORD-2026001");

        assertThat(decision.intent()).isEqualTo(Intent.ESCALATION);
        assertThat(decision.parallelIntents()).isEmpty();
    }

    @Test
    void parsesUnknownIntentFromSupervisor() {
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("supervisor")).thenReturn("supervisor-prompt");
        when(llmClient.complete(eq("SUPERVISOR"), eq("supervisor-prompt"), anyString()))
                .thenReturn(Optional.of("{\"intent\":\"UNKNOWN\",\"confidence\":0.6,\"reason\":\"insufficient\"}"));

        RoutingDecision decision = classifier.classify("帮我看看");

        assertThat(decision.intent()).isEqualTo(Intent.UNKNOWN);
        assertThat(decision.reason()).isEqualTo("llm:insufficient");
    }

    @Test
    void directRuleDecisionUsesStructuredScoresInsteadOfReasonText() {
        RuleBasedRouter mockedRouter = org.mockito.Mockito.mock(RuleBasedRouter.class);
        when(mockedRouter.route(anyString(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RoutingDecision(
                        Intent.KNOWLEDGE, 0.95,
                        "rule:escalation=1,refund=1,order=1,knowledge=1",
                        List.of(),
                        new RoutingDecision.DomainScores(0, 0, 0, 1),
                        false,
                        RoutingDecision.Source.RULE));
        HybridIntentClassifier structured =
                new HybridIntentClassifier(llmClient, mockedRouter, promptLoader, new ObjectMapper());

        RoutingDecision decision = structured.classify("这个多少钱？");

        assertThat(decision.intent()).isEqualTo(Intent.KNOWLEDGE);
        verifyNoInteractions(llmClient);
    }

    @Test
    void mixedStructuredScoresSendDecisionToLlmEvenWhenReasonTextLooksSingleDomain() {
        RuleBasedRouter mockedRouter = org.mockito.Mockito.mock(RuleBasedRouter.class);
        when(mockedRouter.route(anyString(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RoutingDecision(
                        Intent.KNOWLEDGE, 0.95,
                        "rule:knowledge=1",
                        List.of(),
                        new RoutingDecision.DomainScores(0, 0, 1, 1),
                        false,
                        RoutingDecision.Source.RULE));
        when(llmClient.available()).thenReturn(false);
        HybridIntentClassifier structured =
                new HybridIntentClassifier(llmClient, mockedRouter, promptLoader, new ObjectMapper());

        RoutingDecision decision = structured.classify("订单和政策一起问");

        assertThat(decision.intent()).isEqualTo(Intent.KNOWLEDGE);
        verify(llmClient).available();
    }

    @Test
    void includesSlotSummaryAndRecentHistoryInSupervisorInput() {
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("supervisor")).thenReturn("supervisor-prompt");
        when(llmClient.complete(eq("SUPERVISOR"), eq("supervisor-prompt"), anyString()))
                .thenReturn(Optional.of("{\"intent\":\"REFUND\",\"confidence\":0.92,\"reason\":\"followup\"}"));
        ConversationContextState state = ConversationContextState.empty()
                .withLastOrderNo("ORD-2026001")
                .withLastIntent(Intent.ORDER)
                .withPendingClarification(PendingClarification.AWAITING_REFUND_ORDER_NO);
        List<ChatMessage> history = List.of(
                UserMessage.from("帮我查一下订单 ORD-2026001 到哪了"),
                AiMessage.from("订单 ORD-2026001 当前状态：已签收"));

        RoutingDecision decision = classifier.classify("ORD-2026001", state, history);

        assertThat(decision.intent()).isEqualTo(Intent.REFUND);
        assertThat(decision.reason()).isEqualTo("llm:followup");
        ArgumentCaptor<String> input = ArgumentCaptor.forClass(String.class);
        verify(llmClient).complete(eq("SUPERVISOR"), eq("supervisor-prompt"), input.capture());
        assertThat(input.getValue())
                .contains("ORD-2026001")
                .contains("AWAITING_REFUND_ORDER_NO")
                .contains("帮我查一下订单")
                .contains("订单 ORD-2026001 当前状态：已签收");
    }
}
