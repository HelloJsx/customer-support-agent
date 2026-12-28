package com.support.agent.common.observability;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Thin wrapper around Micrometer Tracing ({@link Tracer}) used to create spans for external/IO
 * boundaries (LLM calls, tool executions, vector retrieval, gateways). When tracing is disabled or
 * no bridge is configured, Micrometer's no-op tracer is used so callers incur no behavior change.
 */
@Component
public class TraceSpans {

    private final Tracer tracer;

    public TraceSpans(Tracer tracer) {
        this.tracer = tracer == null ? Tracer.NOOP : tracer;
    }

    public static TraceSpans noop() {
        return new TraceSpans(Tracer.NOOP);
    }

    public boolean enabled() {
        return tracer != Tracer.NOOP;
    }

    /**
     * Starts a span, applies the supplied tags, and executes {@code action} with the span in the
     * current tracer scope. Exceptions are recorded on the span and rethrown.
     */
    public <T> T observe(String name, Map<String, String> tags, Supplier<T> action) {
        Span span = tracer.nextSpan().name(name);
        applyTags(span, tags);
        span.start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            return action.get();
        } catch (RuntimeException | Error ex) {
            span.error(ex);
            throw ex;
        } finally {
            span.end();
        }
    }

    public void observe(String name, Map<String, String> tags, Runnable action) {
        observe(name, tags, () -> {
            action.run();
            return null;
        });
    }

    /** Adds a tag to the span currently in scope on this thread, if any. */
    public void tagCurrent(String key, String value) {
        if (key == null || value == null) {
            return;
        }
        Span current = tracer.currentSpan();
        if (current != null) {
            current.tag(key, value);
        }
    }

    /** Adds a numeric tag to the span currently in scope on this thread, if any. */
    public void tagCurrent(String key, long value) {
        tagCurrent(key, Long.toString(value));
    }

    /** Captures the current trace context so worker threads stay parented to the caller span. */
    public Runnable wrapContext(Runnable task) {
        return tracer.currentTraceContext().wrap(task);
    }

    public <T> Callable<T> wrapContext(Callable<T> task) {
        return tracer.currentTraceContext().wrap(task);
    }

    /** Returns the current trace id when tracing is active; useful for diagnostics and tests. */
    public String currentTraceId() {
        TraceContext context = tracer.currentTraceContext().context();
        return context == null ? null : context.traceId();
    }

    private void applyTags(Span span, Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            return;
        }
        tags.forEach((key, value) -> {
            if (key != null && value != null) {
                span.tag(key, value);
            }
        });
    }
}
