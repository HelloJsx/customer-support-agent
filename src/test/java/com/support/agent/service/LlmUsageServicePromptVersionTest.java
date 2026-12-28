package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.support.agent.config.AiProperties;
import com.support.agent.model.entity.LlmUsage;
import com.support.agent.repository.LlmUsageRepository;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class LlmUsageServicePromptVersionTest {

    @Test
    void flushPersistsPromptVersionAndLatency() {
        LlmUsageRepository repository = mock(LlmUsageRepository.class);
        when(repository.save(any(LlmUsage.class))).thenAnswer(invocation -> invocation.getArgument(0));
        LlmUsageService service = new LlmUsageService(repository, new AiProperties());

        service.begin();
        service.record("ORDER", "test-model", new TokenUsage(10, 5, 15), "sha256:abcdef0123456789", 321L);
        service.record("ORDER", "test-model", new TokenUsage(1, 1, 2));
        service.flush(null, "conv-usage");
        service.clear();

        ArgumentCaptor<LlmUsage> captor = ArgumentCaptor.forClass(LlmUsage.class);
        verify(repository, org.mockito.Mockito.times(2)).save(captor.capture());
        LlmUsage first = captor.getAllValues().get(0);
        assertThat(first.getPromptVersion()).isEqualTo("sha256:abcdef0123456789");
        assertThat(first.getLatencyMs()).isEqualTo(321L);
        LlmUsage second = captor.getAllValues().get(1);
        assertThat(second.getPromptVersion()).isNull();
        assertThat(second.getLatencyMs()).isZero();
    }
}
