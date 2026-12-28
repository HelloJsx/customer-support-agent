package com.support.agent.common.async;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class AsyncContextPropagationTest {

    @AfterEach
    void clearContext() {
        MDC.clear();
        SecurityContextHolder.clearContext();
    }

    @Test
    void wrappedRunnableSeesCallerMdcAndSecurityContext() throws Exception {
        MDC.put("traceId", "trace-123");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of()));

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<String[]> future = executor.submit(AsyncContextPropagation.wrap(() -> new String[] {
                    MDC.get("traceId"),
                    SecurityContextHolder.getContext().getAuthentication().getName()
            }));

            assertThat(future.get()).containsExactly("trace-123", "alice");
        }
        assertThat(MDC.get("traceId")).isEqualTo("trace-123");
        assertThat(SecurityContextHolder.getContext().getAuthentication().getName()).isEqualTo("alice");
    }

    @Test
    void wrappedCallableSeesCallerMdcAndSecurityContext() throws Exception {
        MDC.put("traceId", "trace-456");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("bob", "n/a", List.of()));

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<String> future = executor.submit(AsyncContextPropagation.wrap(() ->
                    MDC.get("traceId") + ":" + SecurityContextHolder.getContext().getAuthentication().getName()));

            assertThat(future.get()).isEqualTo("trace-456:bob");
        }
    }

    @Test
    void virtualThreadExecutorPropagatesContextAutomaticallyAndRestoresCallerContext() throws Exception {
        MDC.put("traceId", "trace-789");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("carol", "n/a", List.of()));

        try (ExecutorService executor = AsyncContextPropagation.newVirtualThreadExecutor()) {
            Future<String[]> future = executor.submit(() -> new String[] {
                    MDC.get("traceId"),
                    SecurityContextHolder.getContext().getAuthentication().getName()
            });

            assertThat(future.get()).containsExactly("trace-789", "carol");
        }
        assertThat(MDC.get("traceId")).isEqualTo("trace-789");
        assertThat(SecurityContextHolder.getContext().getAuthentication().getName()).isEqualTo("carol");
    }
}
