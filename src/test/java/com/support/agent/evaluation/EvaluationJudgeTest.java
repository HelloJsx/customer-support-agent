package com.support.agent.evaluation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.config.EvaluationProperties;
import com.support.agent.config.PromptLoader;
import com.support.agent.model.enums.Intent;
import com.support.agent.service.LlmClient;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class EvaluationJudgeTest {

    private static final EvaluationCase CASE = new EvaluationCase(
            "J1", "退货政策是什么？", Intent.KNOWLEDGE, "knowledgeSearch", false,
            List.of(), List.of(), List.of(), List.of(), List.of("refund-policy.md"),
            true, false, false, null, "knowledge", null);

    @Test
    void unavailableJudgeModelIsReportedAsUnscoredInsteadOfFailingTheCase() {
        LlmClient llmClient = mock(LlmClient.class);
        PromptLoader promptLoader = mock(PromptLoader.class);
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("evaluation-judge")).thenReturn("judge");
        when(llmClient.complete(eq("EVALUATOR"), anyString(), anyString()))
                .thenReturn(Optional.empty());
        EvaluationJudge judge = new EvaluationJudge(llmClient, promptLoader, judgeProperties(), new ObjectMapper());

        Optional<EvaluationJudge.Judgement> judgement = judge.judge(CASE, null, List.of());

        assertThat(judgement).isPresent();
        assertThat(judgement.get().scored()).isFalse();
        assertThat(judgement.get().passed()).isFalse();
        assertThat(judgement.get().reason()).contains("不可用");
    }

    @Test
    void validJudgeJsonIsScored() {
        LlmClient llmClient = mock(LlmClient.class);
        PromptLoader promptLoader = mock(PromptLoader.class);
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("evaluation-judge")).thenReturn("judge");
        when(llmClient.complete(eq("EVALUATOR"), anyString(), anyString()))
                .thenReturn(Optional.of("```json\n{\"score\":0.88,\"passed\":true,\"reason\":\"有引用且准确\"}\n```"));
        EvaluationJudge judge = new EvaluationJudge(llmClient, promptLoader, judgeProperties(), new ObjectMapper());

        Optional<EvaluationJudge.Judgement> judgement = judge.judge(CASE, null, List.of());

        assertThat(judgement).isPresent();
        assertThat(judgement.get().scored()).isTrue();
        assertThat(judgement.get().passed()).isTrue();
        assertThat(judgement.get().score()).isEqualTo(0.88);
    }

    private EvaluationProperties judgeProperties() {
        EvaluationProperties properties = new EvaluationProperties();
        properties.setLlmJudgeEnabled(true);
        return properties;
    }
}
