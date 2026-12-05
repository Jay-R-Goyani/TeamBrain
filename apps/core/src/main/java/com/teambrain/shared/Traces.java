package com.teambrain.shared;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Spans for the steps of a request (search, permission checks, model calls), on top of Micrometer
 * Tracing. Tags get the {@code tb.} prefix and must never carry content: no question, prompt, answer
 * or document text, only ids, counts, sizes, durations and outcomes.
 *
 * <p>A request's trace is tied to its workspace and user by {@link #identify}, which the trace store
 * uses to decide what it keeps and who may see it. Work handed to another thread keeps its place in
 * the trace through {@link #wrap}.
 */
@Component
public class Traces {

    /** Tracing off: steps cost nothing and nothing is recorded. */
    public static final Traces NOOP = new Traces(Tracer.NOOP);

    public static final String PREFIX = "tb.";
    // how long a trace stays attributable after it was identified: longer than any request
    private static final Duration KEEP = Duration.ofMinutes(15);

    /** Who a trace belongs to, and the request id the user saw (X-Request-Id, errorId). */
    public record Identity(UUID tenantId, UUID userId, String requestId, long atMillis) {
    }

    private final Tracer tracer;
    private final Map<String, Identity> identities = new ConcurrentHashMap<>();
    private final AtomicInteger sincePrune = new AtomicInteger();

    @Autowired
    Traces(ObjectProvider<Tracer> tracer) {
        this(tracer.getIfAvailable(() -> Tracer.NOOP));
    }

    public Traces(Tracer tracer) {
        this.tracer = tracer;
    }

    /** A child of the current span (or a new trace), current on this thread until closed. */
    public Step step(String name) {
        Span span = tracer.nextSpan().name(name).start();
        return new Step(span, tracer.withSpan(span));
    }

    /** Runs on another thread as part of the current span. */
    public Runnable wrap(Runnable task) {
        return tracer.currentTraceContext().wrap(task);
    }

    public <T> Callable<T> wrap(Callable<T> task) {
        return tracer.currentTraceContext().wrap(task);
    }

    /** The current trace id, or null when there is no trace. */
    public String traceId() {
        var context = tracer.currentTraceContext().context();
        // the no-op tracer answers with an empty id
        return context == null || context.traceId() == null || context.traceId().isEmpty() ? null : context.traceId();
    }

    /** Ties the current trace to a workspace and user; the first call wins. */
    public void identify(UUID tenantId, UUID userId) {
        String traceId = traceId();
        if (traceId == null) {
            return;
        }
        long now = System.currentTimeMillis();
        identities.putIfAbsent(traceId, new Identity(tenantId, userId, MDC.get("requestId"), now));
        if (sincePrune.incrementAndGet() >= 256) {
            sincePrune.set(0);
            identities.values().removeIf(i -> now - i.atMillis() > KEEP.toMillis());
        }
    }

    /** The current trace is not kept (e.g. the requests page reading traces). */
    public void exclude() {
        String traceId = traceId();
        if (traceId != null) {
            // no workspace: never stored, pruned like any other entry
            identities.put(traceId, new Identity(null, null, null, System.currentTimeMillis()));
        }
    }

    public Optional<Identity> identity(String traceId) {
        var identity = identities.get(traceId);
        return identity == null || identity.tenantId() == null ? Optional.empty() : Optional.of(identity);
    }

    /** One step of a request. Close it (try-with-resources) on the thread that opened it. */
    public static final class Step implements AutoCloseable {

        private final Span span;
        private final Tracer.SpanInScope scope;

        private Step(Span span, Tracer.SpanInScope scope) {
            this.span = span;
            this.scope = scope;
        }

        public Step tag(String key, String value) {
            if (value != null) {
                span.tag(PREFIX + key, value);
            }
            return this;
        }

        public Step tag(String key, long value) {
            span.tag(PREFIX + key, value);
            return this;
        }

        public Step tag(String key, boolean value) {
            span.tag(PREFIX + key, value);
            return this;
        }

        /** Marks the step failed with the error's class name only: messages may quote content. */
        public Step fail(Throwable error) {
            return fail(error.getClass().getSimpleName());
        }

        public Step fail(String reason) {
            span.tag(PREFIX + "error", reason);
            span.error(new Failure(reason));
            return this;
        }

        @Override
        public void close() {
            scope.close();
            span.end();
        }
    }

    /** What a failed span records: a name, no message from the original error, no stack. */
    private static final class Failure extends RuntimeException {

        Failure(String reason) {
            super(reason, null, false, false);
        }
    }
}
