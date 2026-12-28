package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.support.agent.config.AiProperties;
import com.support.agent.model.dto.usage.UsageSummaryView;
import com.support.agent.model.entity.LlmUsage;
import com.support.agent.repository.LlmUsageRepository;
import dev.langchain4j.model.output.TokenUsage;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Sort;

class LlmUsageServiceSummaryTest {

    @Test
    void summaryUsesDatabaseAggregationsInsteadOfFindAll() {
        LlmUsageRepository repository = mock(LlmUsageRepository.class);
        LlmUsageService service = new LlmUsageService(repository, new AiProperties());
        Instant from = Instant.parse("2026-01-01T00:00:00Z");
        Instant to = Instant.parse("2026-02-01T00:00:00Z");
        when(repository.aggregateTotals(from, to)).thenReturn(List.<Object[]>of(
                new Object[]{3L, 300L, 60L, 360L, new BigDecimal("0.012345")}));
        when(repository.aggregateByAgent(from, to)).thenReturn(List.<Object[]>of(
                new Object[]{"ORDER", 2L, 200L, 40L, 240L, new BigDecimal("0.008")},
                new Object[]{"KNOWLEDGE", 1L, 100L, 20L, 120L, new BigDecimal("0.004345")}));
        when(repository.aggregateByModel(from, to)).thenReturn(List.<Object[]>of(
                new Object[]{"deepseek-chat", 3L, 300L, 60L, 360L, new BigDecimal("0.012345")}));

        UsageSummaryView summary = service.summary(from, to);

        assertThat(summary.calls()).isEqualTo(3);
        assertThat(summary.inputTokens()).isEqualTo(300);
        assertThat(summary.outputTokens()).isEqualTo(60);
        assertThat(summary.totalTokens()).isEqualTo(360);
        assertThat(summary.estimatedCost()).isEqualByComparingTo("0.012345");
        assertThat(summary.byAgent()).hasSize(2);
        assertThat(summary.byAgent().get(0).key()).isEqualTo("ORDER");
        assertThat(summary.byAgent().get(0).calls()).isEqualTo(2);
        assertThat(summary.byModel()).hasSize(1);
        assertThat(summary.byModel().get(0).key()).isEqualTo("deepseek-chat");
        verify(repository).aggregateTotals(from, to);
        verify(repository).aggregateByAgent(from, to);
        verify(repository).aggregateByModel(from, to);
        verify(repository, never()).findAll(any(Sort.class));
    }

    @Test
    void flushUsesPerModelPricingWithGlobalFallback() {
        LlmUsageRepository repository = mock(LlmUsageRepository.class);
        when(repository.save(any(LlmUsage.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AiProperties properties = new AiProperties();
        properties.setInputCostPerMillionTokens(1.0);
        properties.setOutputCostPerMillionTokens(2.0);
        AiProperties.ModelPrice cheap = new AiProperties.ModelPrice();
        cheap.setInputCostPerMillionTokens(0.5);
        cheap.setOutputCostPerMillionTokens(1.0);
        properties.getModelPrices().put("cheap-model", cheap);
        LlmUsageService service = new LlmUsageService(repository, properties);

        service.begin();
        service.record("ORDER", "cheap-model", new TokenUsage(10, 5, 15));
        service.record("ORDER", "default-model", new TokenUsage(10, 5, 15));
        service.flush(null, "conv-pricing");
        service.clear();

        ArgumentCaptor<LlmUsage> captor = ArgumentCaptor.forClass(LlmUsage.class);
        verify(repository, times(2)).save(captor.capture());
        List<LlmUsage> saved = captor.getAllValues();
        assertThat(saved.stream().filter(row -> "cheap-model".equals(row.getModel())).findFirst().orElseThrow()
                .getEstimatedCost()).isEqualByComparingTo("0.000010");
        assertThat(saved.stream().filter(row -> "default-model".equals(row.getModel())).findFirst().orElseThrow()
                .getEstimatedCost()).isEqualByComparingTo("0.000020");
    }
}
