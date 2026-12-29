package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.AgentProperties;
import com.support.agent.config.ChatLimitProperties;
import com.support.agent.model.dto.chat.ChatRequest;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ChatAdmissionLifecycleTest {

    @Mock
    private AgentOrchestrator orchestrator;

    private StreamingChatService streamingService;

    @AfterEach
    void tearDown() {
        if (streamingService != null) {
            streamingService.shutdown();
        }
    }

    @Test
    void streamingPermitIsHeldUntilTaskCompletesAndReleasedAfterSuccess() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            finish.await(5, TimeUnit.SECONDS);
            return null;
        }).when(orchestrator).chatStreaming(any(), any());
        ChatAdmissionService admission = admissionWithConcurrencyOne();
        streamingService = streamingService(admission);

        streamingService.stream(new ChatRequest("CUST-001", null, "hello"));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> admission.acquire("CUST-001"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).errorCode())
                        .isEqualTo(ErrorCode.CHAT_CONCURRENCY_LIMITED));

        finish.countDown();
        assertPermitEventuallyAvailable(admission, "CUST-001");
    }

    @Test
    void streamingPermitIsReleasedWhenPipelineThrows() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            throw new IllegalStateException("pipeline failed");
        }).when(orchestrator).chatStreaming(any(), any());
        ChatAdmissionService admission = admissionWithConcurrencyOne();
        streamingService = streamingService(admission);

        streamingService.stream(new ChatRequest("CUST-001", null, "hello"));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertPermitEventuallyAvailable(admission, "CUST-001");
    }

    private StreamingChatService streamingService(ChatAdmissionService admission) {
        AgentProperties agentProperties = new AgentProperties();
        agentProperties.setSseTimeout(Duration.ofSeconds(10));
        return new StreamingChatService(orchestrator, new ObjectMapper(), agentProperties,
                TraceSpans.noop(), admission);
    }

    private ChatAdmissionService admissionWithConcurrencyOne() {
        ChatLimitProperties properties = new ChatLimitProperties();
        properties.setEnabled(true);
        properties.setMaxConcurrentPerCustomer(1);
        properties.setMaxRequestsPerWindow(100);
        return new ChatAdmissionService(properties);
    }

    private void assertPermitEventuallyAvailable(ChatAdmissionService admission, String customerNo)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (true) {
            try {
                admission.acquire(customerNo).close();
                return;
            } catch (BusinessException ex) {
                assertThat(ex.errorCode()).isEqualTo(ErrorCode.CHAT_CONCURRENCY_LIMITED);
                if (System.nanoTime() > deadline) {
                    throw ex;
                }
                Thread.sleep(10);
            }
        }
    }
}
