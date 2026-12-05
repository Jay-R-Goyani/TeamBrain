package com.teambrain.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.tracing.otel.bridge.OtelBaggageManager;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Request steps as spans: nesting across threads, model HTTP attempts, failures without content. */
class TracesTests {

    // the tracing the application runs with: Micrometer over the OpenTelemetry SDK, ended spans kept here
    final List<SpanData> ended = new CopyOnWriteArrayList<>();
    final SdkTracerProvider provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(
            new SpanExporter() {
                @Override
                public CompletableResultCode export(Collection<SpanData> spans) {
                    ended.addAll(spans);
                    return CompletableResultCode.ofSuccess();
                }

                @Override
                public CompletableResultCode flush() {
                    return CompletableResultCode.ofSuccess();
                }

                @Override
                public CompletableResultCode shutdown() {
                    return CompletableResultCode.ofSuccess();
                }
            })).build();
    final OtelCurrentTraceContext context = new OtelCurrentTraceContext();
    final Traces traces = new Traces(new OtelTracer(provider.get("test"), context, event -> {
    }, new OtelBaggageManager(context, List.of(), List.of())));
    HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
        provider.close();
    }

    SpanData span(String name) {
        return ended.stream().filter(s -> name.equals(s.getName())).findFirst()
                .orElseThrow(() -> new AssertionError(name + " not recorded"));
    }

    static Map<String, String> tags(SpanData span) {
        var out = new java.util.HashMap<String, String>();
        span.getAttributes().forEach((k, v) -> out.put(k.getKey(), String.valueOf(v)));
        return out;
    }

    @Test
    void workHandedToAnotherThreadStaysInTheRequestsTrace() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor(); var parent = traces.step("answer")) {
            parent.tag("answer.kind", "answer");
            executor.submit(traces.wrap(() -> {
                try (var child = traces.step("llm call")) {
                    child.tag("llm.model", "m");
                }
            })).get();
        }
        assertThat(span("llm call").getParentSpanId()).isEqualTo(span("answer").getSpanId());
        assertThat(span("llm call").getTraceId()).isEqualTo(span("answer").getTraceId());
        assertThat(tags(span("llm call"))).containsEntry("tb.llm.model", "m");
    }

    @Test
    void aFailureRecordsTheErrorClassNotItsMessage() {
        try (var step = traces.step("search")) {
            step.fail(new IllegalStateException("the salary bands for 2026 are"));
        }
        assertThat(tags(span("search"))).containsEntry("tb.error", "IllegalStateException");
        assertThat(span("search").getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        // the recorded exception event carries the class name only
        assertThat(span("search").getEvents().toString()).doesNotContain("salary");
    }

    @Test
    void aTraceBelongsToTheWorkspaceThatIdentifiedItUnlessExcluded() {
        UUID tenant = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        String traceId;
        try (var step = traces.step("request")) {
            step.tag("http.route", "/api/v1/answers");
            traceId = traces.traceId();
            traces.identify(tenant, user);
            traces.identify(UUID.randomUUID(), UUID.randomUUID());  // the first call wins
        }
        assertThat(traces.identity(traceId)).hasValueSatisfying(i -> {
            assertThat(i.tenantId()).isEqualTo(tenant);
            assertThat(i.userId()).isEqualTo(user);
        });
        try (var step = traces.step("reading traces")) {
            step.tag("http.route", "/api/v1/workspace/requests");
            traceId = traces.traceId();
            traces.identify(tenant, user);
            traces.exclude();
        }
        assertThat(traces.identity(traceId)).isEmpty();
        assertThat(Traces.NOOP.traceId()).isNull();
    }

    @Test
    void aModelCallRecordsItsAttemptsAndStatus() throws IOException {
        var calls = new AtomicInteger();
        String url = serve(exchange -> {
            boolean first = calls.getAndIncrement() == 0;
            byte[] body = (first ? "{}" : "{\"ok\":true}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(first ? 503 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        var http = new ModelHttp(JsonMapper.builder().build(), Duration.ofSeconds(5), 2, traces);
        assertThat(http.post(url, Map.of(), Map.of("prompt", "secret question")).path("ok").asBoolean()).isTrue();
        var tags = tags(span("model http"));
        assertThat(tags).containsEntry("tb.http.attempts", "2").containsEntry("tb.http.status", "200")
                .containsEntry("tb.http.host", "127.0.0.1").containsEntry("tb.http.path", "/api/chat")
                .doesNotContainKey("tb.error");
        assertThat(tags.values()).noneMatch(v -> v.contains("secret"));
    }

    @Test
    void aStreamThatBreaksIsAFailedStep() throws IOException {
        String url = serve(exchange -> {
            byte[] body = "{\"message\":{\"content\":\"Hi\"}}\n{\"error\":\"runner crashed\"}\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        var http = new ModelHttp(JsonMapper.builder().build(), Duration.ofSeconds(5), 0, traces);
        assertThatThrownBy(() -> http.stream(url, Map.of(), Map.of(), line -> {
        })).isInstanceOf(ModelHttp.ModelException.class);
        var tags = tags(span("model http stream"));
        assertThat(tags).containsEntry("tb.http.status", "200").containsEntry("tb.http.stream_lines", "1")
                .containsKey("tb.error");
        assertThat(tags.get("tb.error")).doesNotContain("crashed");
    }

    private String serve(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/chat";
    }
}
