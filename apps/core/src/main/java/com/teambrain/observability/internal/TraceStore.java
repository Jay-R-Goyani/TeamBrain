package com.teambrain.observability.internal;

import com.teambrain.observability.TraceProperties;
import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes the spans of identified requests (a trace that {@link Traces#identify} tied to a workspace)
 * to {@code trace_span}. Runs on the tracing SDK's export thread, in batches, after the spans ended;
 * spans of background work (syncs, indexing) and of anonymous requests are not kept.
 *
 * <p>Only TeamBrain's own steps (spans with {@code tb.*} tags) and the request itself are stored, with those
 * tags and the HTTP method, route, status and outcome: a library's spans and tags (a Redis command, a full
 * URL, a header) never reach the table.
 */
class TraceStore implements SpanExporter {

    private static final Logger log = LoggerFactory.getLogger(TraceStore.class);
    // HTTP server tags worth keeping, under shorter names; everything else not ours is dropped
    private static final Map<String, String> HTTP = Map.of("method", "http.method", "uri", "http.route",
            "status", "http.status", "outcome", "http.outcome", "exception", "http.exception");
    private static final int MAX_VALUE_CHARS = 200;
    private static final int MAX_OPEN_TRACES = 20_000;

    private final JdbcTemplate jdbc;
    // looked up on first export: Traces needs the tracer, which is built with this exporter
    private final ObjectProvider<Traces> traces;
    private final JsonMapper json;
    private final MeterRegistry meters;
    private final int maxSpansPerTrace;
    private final Map<String, AtomicInteger> perTrace = new ConcurrentHashMap<>();

    TraceStore(JdbcTemplate jdbc, ObjectProvider<Traces> traces, JsonMapper json, MeterRegistry meters, TraceProperties props) {
        this.jdbc = jdbc;
        this.traces = traces;
        this.json = json;
        this.meters = meters;
        this.maxSpansPerTrace = props.maxSpansPerTrace();
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        var traces = this.traces.getObject();
        var rows = new ArrayList<Object[]>();
        int dropped = 0;
        for (SpanData span : spans) {
            var who = traces.identity(span.getTraceId()).orElse(null);
            if (who == null) {
                continue;
            }
            var parent = span.getParentSpanContext();
            boolean root = !parent.isValid() || parent.isRemote();
            var attributes = attributes(span);
            if (!root && attributes.isEmpty()) {
                continue;  // a library's span (a Redis command, ...): OTLP backends get it, the requests page doesn't
            }
            if (root) {
                perTrace.remove(span.getTraceId());
            } else if (perTrace.computeIfAbsent(span.getTraceId(), k -> new AtomicInteger()).incrementAndGet()
                    > maxSpansPerTrace) {
                dropped++;
                continue;
            }
            boolean error = span.getStatus().getStatusCode() == StatusCode.ERROR
                    || "SERVER_ERROR".equals(attributes.get("http.outcome"));
            rows.add(new Object[] {who.tenantId(), span.getTraceId(), span.getSpanId(),
                    root || !parent.isValid() ? null : parent.getSpanId(), root, who.userId(),
                    root ? who.requestId() : null, clip(span.getName()),
                    Timestamp.from(Instant.ofEpochSecond(0, span.getStartEpochNanos())),
                    Math.max(0, TimeUnit.NANOSECONDS.toMicros(span.getEndEpochNanos() - span.getStartEpochNanos())),
                    error, json.writeValueAsString(attributes)});
        }
        if (perTrace.size() > MAX_OPEN_TRACES) {
            perTrace.clear();  // requests whose root never arrived; a few traces may then keep more spans
        }
        if (dropped > 0) {
            meters.counter("teambrain.traces.spans", "result", "dropped").increment(dropped);
        }
        if (rows.isEmpty()) {
            return CompletableResultCode.ofSuccess();
        }
        try {
            jdbc.batchUpdate("""
                    INSERT INTO trace_span (tenant_id, trace_id, span_id, parent_id, is_root, user_id, request_id, name,
                        started_at, duration_us, error, attributes)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                    ON CONFLICT DO NOTHING""", rows);
            meters.counter("teambrain.traces.spans", "result", "stored").increment(rows.size());
            return CompletableResultCode.ofSuccess();
        } catch (RuntimeException e) {
            // a trace is diagnostics: losing one must never affect a request
            log.warn("Could not store {} request spans: {}", rows.size(), e.getClass().getSimpleName());
            meters.counter("teambrain.traces.spans", "result", "failed").increment(rows.size());
            return CompletableResultCode.ofFailure();
        }
    }

    private static Map<String, Object> attributes(SpanData span) {
        var out = new LinkedHashMap<String, Object>();
        span.getAttributes().forEach((AttributeKey<?> key, Object value) -> {
            String name = key.getKey();
            String kept = name.startsWith(Traces.PREFIX) ? name.substring(Traces.PREFIX.length()) : HTTP.get(name);
            if (kept != null && value != null) {
                out.put(kept, value instanceof String s ? clip(s) : value);
            }
        });
        // Spring tags the HTTP status as text
        if (out.get("http.status") instanceof String s && s.matches("\\d{3}")) {
            out.put("http.status", Integer.parseInt(s));
        }
        return out;
    }

    private static String clip(String s) {
        return s.length() <= MAX_VALUE_CHARS ? s : s.substring(0, MAX_VALUE_CHARS);
    }

    @Override
    public CompletableResultCode flush() {
        return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
        return CompletableResultCode.ofSuccess();
    }
}
