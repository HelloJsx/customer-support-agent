package com.support.agent.common.async;

import java.util.Map;
import java.util.concurrent.Callable;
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
}
