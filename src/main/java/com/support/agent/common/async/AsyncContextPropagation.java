package com.support.agent.common.async;

import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.MDC;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Captures SLF4J MDC (traceId) and Spring SecurityContext on the submitting thread and restores
 * them around task execution on worker threads, cleaning up afterwards.
 */
public final class AsyncContextPropagation {

    private AsyncContextPropagation() {
    }

    /**
     * Creates a virtual-thread executor that automatically propagates MDC and SecurityContext for
     * every submitted task.
     */
    public static ExecutorService newVirtualThreadExecutor() {
        return new ContextPropagatingExecutorService(Executors.newVirtualThreadPerTaskExecutor());
    }

    public static Runnable wrap(Runnable task) {
        Map<String, String> mdc = MDC.getCopyOfContextMap();
        SecurityContext securityContext = captureSecurityContext();
        return () -> {
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            SecurityContext previousSecurity = SecurityContextHolder.getContext();
            try {
                apply(mdc, securityContext);
                task.run();
            } finally {
                apply(previousMdc, previousSecurity);
            }
        };
    }

    public static <T> Callable<T> wrap(Callable<T> task) {
        Map<String, String> mdc = MDC.getCopyOfContextMap();
        SecurityContext securityContext = captureSecurityContext();
        return () -> {
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            SecurityContext previousSecurity = SecurityContextHolder.getContext();
            try {
                apply(mdc, securityContext);
                return task.call();
            } finally {
                apply(previousMdc, previousSecurity);
            }
        };
    }

    private static SecurityContext captureSecurityContext() {
        SecurityContext copy = SecurityContextHolder.createEmptyContext();
        copy.setAuthentication(SecurityContextHolder.getContext().getAuthentication());
        return copy;
    }

    private static void apply(Map<String, String> mdc, SecurityContext securityContext) {
        if (mdc == null || mdc.isEmpty()) {
            MDC.clear();
        } else {
            MDC.setContextMap(mdc);
        }
        if (securityContext == null) {
            SecurityContextHolder.clearContext();
        } else {
            SecurityContextHolder.setContext(securityContext);
        }
    }

    private static final class ContextPropagatingExecutorService extends AbstractExecutorService {

        private final ExecutorService delegate;

        private ContextPropagatingExecutorService(ExecutorService delegate) {
            this.delegate = delegate;
        }

        @Override
        public void execute(Runnable command) {
            delegate.execute(wrap(command));
        }

        @Override
        public void shutdown() {
            delegate.shutdown();
        }

        @Override
        public List<Runnable> shutdownNow() {
            return delegate.shutdownNow();
        }

        @Override
        public boolean isShutdown() {
            return delegate.isShutdown();
        }

        @Override
        public boolean isTerminated() {
            return delegate.isTerminated();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            return delegate.awaitTermination(timeout, unit);
        }
    }
}
