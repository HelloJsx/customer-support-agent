package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.support.agent.config.AiProperties;
import com.support.agent.model.entity.LlmUsage;
import com.support.agent.repository.LlmUsageRepository;
import dev.langchain4j.model.output.TokenUsage;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class LlmUsageServiceParallelTest {

    @Test
    void workerThreadUsageIsExplicitlyPropagatedAndFlushedWithTheRequest() throws Exception {
        LlmUsageRepository repository = mock(LlmUsageRepository.class);
        when(repository.save(any(LlmUsage.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AiProperties aiProperties = new AiProperties();
        aiProperties.setInputCostPerMillionTokens(1.0);
        aiProperties.setOutputCostPerMillionTokens(2.0);
        LlmUsageService service = new LlmUsageService(repository, aiProperties);

        service.begin();
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<?> future = executor.submit(service.wrap(
                    () -> service.record("ORDER", "test-model", new TokenUsage(10, 5, 15))));
            future.get(2, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        UUID ticketId = UUID.randomUUID();
        service.flush(ticketId, "conv-parallel");
        service.clear();

        ArgumentCaptor<LlmUsage> captor = ArgumentCaptor.forClass(LlmUsage.class);
        verify(repository).save(captor.capture());
        LlmUsage saved = captor.getValue();
        assertThat(saved.getTicketId()).isEqualTo(ticketId);
        assertThat(saved.getConversationId()).isEqualTo("conv-parallel");
        assertThat(saved.getAgent()).isEqualTo("ORDER");
        assertThat(saved.getModel()).isEqualTo("test-model");
        assertThat(saved.getInputTokens()).isEqualTo(10);
        assertThat(saved.getOutputTokens()).isEqualTo(5);
        assertThat(saved.getTotalTokens()).isEqualTo(15);
        assertThat(saved.getEstimatedCost()).isEqualByComparingTo(new BigDecimal("0.000020"));
    }

    @Test
    void lateWorkerAfterFlushCannotPolluteNextRequest() throws Exception {
        LlmUsageRepository repository = mock(LlmUsageRepository.class);
        when(repository.save(any(LlmUsage.class))).thenAnswer(invocation -> invocation.getArgument(0));
        LlmUsageService service = new LlmUsageService(repository, new AiProperties());
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);

        service.begin();
        Runnable lateWorker = service.wrap(() -> {
            try {
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            service.record("LATE", "test-model", new TokenUsage(50, 50, 100));
            finished.countDown();
        });
        service.flush(null, "conv-old");
        service.clear();

        service.begin();
        service.record("ORDER", "test-model", new TokenUsage(1, 1, 2));
        Thread worker = new Thread(lateWorker);
        worker.start();
        release.countDown();
        worker.join(2000);
        assertThat(finished.getCount()).isZero();
        service.flush(null, "conv-new");
        service.clear();

        ArgumentCaptor<LlmUsage> captor = ArgumentCaptor.forClass(LlmUsage.class);
        verify(repository).save(captor.capture());
        List<LlmUsage> saved = captor.getAllValues();
        assertThat(saved).hasSize(1);
        assertThat(saved.get(0).getConversationId()).isEqualTo("conv-new");
        assertThat(saved.get(0).getAgent()).isEqualTo("ORDER");
        assertThat(saved.get(0).getTotalTokens()).isEqualTo(2);
    }
}
