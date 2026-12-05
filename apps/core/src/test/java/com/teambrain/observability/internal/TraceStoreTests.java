package com.teambrain.observability.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.Users;
import com.teambrain.observability.TraceProperties;
import com.teambrain.permissions.PermissionFixtures;
import com.teambrain.permissions.PermissionFixtures.TestTenant;
import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.otel.bridge.OtelBaggageManager;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the trace store keeps: identified requests only, TeamBrain's own steps only, at most a set number
 * per request, the request id on the request itself. Spans come from a real OpenTelemetry tracer and are
 * stored the moment they end.
 */
@IntegrationTest
@AutoConfigureMockMvc
@Import(ConnectorTestSupport.class)
class TraceStoreTests {

    static final int MAX = 3;

    @Autowired
    JdbcTemplate jdbcTemplate;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    JsonMapper json;
    @Autowired
    MeterRegistry meters;
    @Autowired
    IdentityImport identityImport;
    @Autowired
    SourceIdentities sourceIdentities;
    @Autowired
    Users users;
    @Autowired
    Documents documents;

    TestTenant t;
    SdkTracerProvider provider;
    Traces traces;

    @BeforeEach
    void setUp() {
        t = new PermissionFixtures(jdbc, identityImport, sourceIdentities, users, documents).tenant("traces");
        t.group("eng").member("eng", "ana").sync();
        var beans = new StaticListableBeanFactory();
        var store = new TraceStore(jdbcTemplate, beans.getBeanProvider(Traces.class), json, meters,
                new TraceProperties(true, Duration.ofDays(7), MAX));
        provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(store)).build();
        var context = new OtelCurrentTraceContext();
        traces = new Traces(new OtelTracer(provider.get("test"), context, event -> {
        }, new OtelBaggageManager(context, List.of(), List.of())));
        beans.addBean("traces", traces);
    }

    @AfterEach
    void tearDown() {
        provider.close();
        MDC.remove("requestId");
    }

    List<Map<String, Object>> rows(String traceId) {
        return jdbc.sql("SELECT name, is_root, request_id, parent_id FROM trace_span WHERE trace_id = ? ORDER BY is_root DESC, name")
                .param(traceId).query().listOfRows();
    }

    double dropped() {
        var c = meters.find("teambrain.traces.spans").tag("result", "dropped").counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void aRequestKeepsItsOwnStepsUpToTheLimitAndNotALibrarysSpans() {
        double before = dropped();
        MDC.put("requestId", "req-12345678");
        String traceId;
        try (var request = traces.step("http post /api/v1/answers")) {
            request.tag("ignored", true);
            traceId = traces.traceId();
            traces.identify(t.id, t.ref("ana").userId());
            for (int i = 1; i <= 5; i++) {
                try (var step = traces.step("step " + i)) {
                    step.tag("n", i);
                }
            }
            try (var redis = traces.step("mget")) {
                // a library's span: no TeamBrain tags
                assertThat(redis).isNotNull();
            }
        }
        var rows = rows(traceId);
        assertThat(rows).hasSize(1 + MAX);
        assertThat(rows.getFirst()).containsEntry("is_root", true).containsEntry("request_id", "req-12345678")
                .containsEntry("parent_id", null);
        assertThat(rows.subList(1, rows.size())).extracting(r -> r.get("name")).containsExactly("step 1", "step 2", "step 3")
                .doesNotContain("mget");
        assertThat(rows.subList(1, rows.size())).allSatisfy(r -> assertThat(r).containsEntry("request_id", null));
        assertThat(dropped()).isEqualTo(before + 2);
    }

    @Test
    void anUnidentifiedOrExcludedRequestIsNotKept() {
        String anonymous;
        try (var request = traces.step("http get /api/v1/ping")) {
            request.tag("x", 1);
            anonymous = traces.traceId();
            try (var step = traces.step("search")) {
                step.tag("search.results", 3);
            }
        }
        String excluded;
        try (var request = traces.step("http get /api/v1/workspace/requests")) {
            request.tag("x", 1);
            excluded = traces.traceId();
            traces.identify(t.id, t.ref("ana").userId());
            traces.exclude();
            try (var step = traces.step("search")) {
                step.tag("search.results", 3);
            }
        }
        assertThat(rows(anonymous)).isEmpty();
        assertThat(rows(excluded)).isEmpty();
    }
}
