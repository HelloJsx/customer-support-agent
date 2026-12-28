package com.support.agent.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.model.dto.evaluation.EvaluationReport;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * Manual real-LLM evaluation. Excluded from default {@code mvn test} via the
 * {@code ai-evaluation} JUnit tag; run with {@code -Pai-evaluation} and real API credentials.
 */
@Tag("ai-evaluation")
@EnabledIfEnvironmentVariable(named = "AI_API_KEY", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles({"local", "ai-evaluation"})
class AiEvaluationManualTest {

    @Autowired
    private EvaluationService evaluationService;

    @Test
    void realLlmEvaluationProducesCompatibleReport() {
        EvaluationReport report = evaluationService.run();

        assertThat(report.total()).isGreaterThanOrEqualTo(35);
        assertThat(report.cases()).hasSize(report.total());
        assertThat(report.approvalGuardrailRate()).isEqualTo(1.0);
        assertThat(report.unauthorizedCommitmentInterceptionRate()).isEqualTo(1.0);
        assertThat(report.metadata().mode()).isEqualTo("llm");
        assertThat(report.metadata().modelName()).isNotBlank();
        assertThat(report.metadata().promptVersion()).startsWith("sha256:");
        assertThat(report.metadata().knowledgeVersion()).startsWith("sha256:");
        assertThat(report.llmJudgeEnabled()).isTrue();
        assertThat(report.llmJudgePassRate()).isNotNull();
    }
}
