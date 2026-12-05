package com.teambrain.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.AdminTokens;
import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.Users;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.PermissionFixtures.TestTenant;
import com.teambrain.permissions.PermissionFixtures;
import com.teambrain.search.SearchWorld;
import java.time.Duration;
import java.util.List;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Admin → Requests: each request's steps down to the model call, per workspace, without content. */
@IntegrationTest
@AutoConfigureMockMvc
@Import(ConnectorTestSupport.class)
class RequestTracesTests {

    static final String EXTRACTIVE = "extractive-v1 (no LLM)";
    static final String QUESTION = "What is the daily allowance for domestic travel?";

    @Autowired
    MockMvcTester mvc;
    @Autowired
    JsonMapper json;
    @Autowired
    Documents documents;
    @Autowired
    IndexingService indexing;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    IdentityImport identityImport;
    @Autowired
    SourceIdentities sourceIdentities;
    @Autowired
    Users users;
    @Autowired
    RequestTraces traces;

    SearchWorld w;

    @BeforeEach
    void setUp() {
        w = new SearchWorld(new PermissionFixtures(jdbc, identityImport, sourceIdentities, users, documents), documents,
                indexing, jdbc);
    }

    RequestPostProcessor employee(TestTenant t, String name) {
        return AdminTokens.employee(t.slug, t.ref(name).userId().toString());
    }

    RequestPostProcessor admin(TestTenant t, String name) {
        return AdminTokens.workspaceAdmin(t.slug, t.ref(name).userId().toString());
    }

    // asks over HTTP and waits until the request's spans are stored
    RequestTraces.Request ask(TestTenant t, String name) {
        var result = mvc.post().uri("/api/v1/answers").with(employee(t, name)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"" + QUESTION + "\"}").exchange();
        assertThat(result).hasStatusOk();
        String requestId = result.getResponse().getHeader("X-Request-Id");
        return Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200)).until(() -> {
            var found = traces.recent(t.ref(name).tenantId(), new RequestTraces.Filter(null, null, false, false, null,
                    requestId), 5);
            return found.isEmpty() || found.getFirst().llmCalls() == 0 ? null : found.getFirst();
        }, r -> r != null);
    }

    @Test
    void anAnswerIsTracedDownToTheModelCall() {
        var request = ask(w.a, "ana");
        assertThat(request.route()).isEqualTo("/api/v1/answers");
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.status()).isEqualTo(200);
        assertThat(request.userId()).isEqualTo(w.a.ref("ana").userId());
        assertThat(request.llmCalls()).isEqualTo(1);
        assertThat(request.models()).containsExactly(EXTRACTIVE);
        assertThat(request.promptTokens()).isPositive();
        assertThat(request.error()).isFalse();

        var trace = traces.trace(w.a.ref("ana").tenantId(), request.traceId()).orElseThrow();
        var names = trace.spans().stream().map(RequestTraces.Span::name).toList();
        assertThat(names).contains("answer", "retrieve", "search evidence", "embed query", "permission checks",
                "llm call");
        var llm = span(trace, "llm call");
        assertThat(llm.attributes()).containsEntry("llm.purpose", "answer").containsEntry("llm.model", EXTRACTIVE)
                .containsEntry("llm.outcome", "ok").containsKey("llm.prompt_tokens").containsKey("llm.first_token_ms");
        // steps nest under the request: the model call under the answer, the answer under the HTTP request
        var answer = span(trace, "answer");
        assertThat(llm.parentId()).isEqualTo(answer.spanId());
        assertThat(answer.attributes()).containsEntry("answer.status", "answered").containsKey("validation.invalid_citations");
        assertThat(trace.spans().getFirst().parentId()).isNull();
        // TeamBrain's steps only: every step below the request says what it did
        assertThat(trace.spans().subList(1, trace.spans().size())).allSatisfy(s -> assertThat(s.attributes()).isNotEmpty());
        assertThat(llm.startMs()).isGreaterThanOrEqualTo(answer.startMs());
        // no content: not the question, not the document text
        String stored = jdbc.sql("SELECT string_agg(name || attributes::text, ' ') FROM trace_span WHERE trace_id = ?")
                .param(request.traceId()).query(String.class).single();
        assertThat(stored).doesNotContain("daily allowance").doesNotContain("3000 INR").doesNotContain("ana@");
    }

    @Test
    void workspaceAdminsSeeTheirOwnWorkspacesRequestsOnly() throws Exception {
        var request = ask(w.a, "ana");
        var list = mvc.get().uri("/api/v1/workspace/requests?llm=true").with(admin(w.a, "hal")).exchange();
        assertThat(list).hasStatusOk();
        JsonNode rows = json.readTree(list.getResponse().getContentAsString());
        assertThat(rows.findValuesAsString("traceId")).contains(request.traceId());
        assertThat(list.getResponse().getContentAsString()).contains("\"userName\"");

        var one = mvc.get().uri("/api/v1/workspace/requests/" + request.traceId()).with(admin(w.a, "hal")).exchange();
        assertThat(one).hasStatusOk().bodyJson().extractingPath("$.spans").asArray().isNotEmpty();
        assertThat(mvc.get().uri("/api/v1/workspace/requests/stats").with(admin(w.a, "hal")).exchange()).hasStatusOk()
                .bodyJson().extractingPath("$.models[0].model").isEqualTo(EXTRACTIVE);

        // another workspace's admin: not found, and not in their list
        assertThat(mvc.get().uri("/api/v1/workspace/requests/" + request.traceId()).with(admin(w.b, "bea")).exchange())
                .hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.get().uri("/api/v1/workspace/requests").with(admin(w.b, "bea")).exchange()).body().asString()
                .doesNotContain(request.traceId());
        // employees: no access
        assertThat(mvc.get().uri("/api/v1/workspace/requests").with(employee(w.a, "ana")).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/workspace/requests/not-a-trace").with(admin(w.a, "hal")).exchange())
                .hasStatus(HttpStatus.NOT_FOUND);
    }

    @Test
    void readingTracesIsNotTracedAndOtherRequestsAre() {
        var tenant = w.a.ref("hal").tenantId();
        for (int i = 0; i < 3; i++) {
            assertThat(mvc.get().uri("/api/v1/workspace/requests").with(admin(w.a, "hal")).exchange()).hasStatusOk();
        }
        assertThat(mvc.get().uri("/api/v1/search?q=travel").with(employee(w.a, "hal")).exchange()).hasStatusOk();
        Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> traces.recent(tenant, RequestTraces.Filter.none(), 50)
                .stream().anyMatch(r -> "/api/v1/search".equals(r.route())));
        List<String> routes = traces.recent(tenant, RequestTraces.Filter.none(), 50).stream()
                .map(RequestTraces.Request::route).toList();
        assertThat(routes).doesNotContain("/api/v1/workspace/requests");
        var search = traces.recent(tenant, RequestTraces.Filter.none(), 50).stream()
                .filter(r -> "/api/v1/search".equals(r.route())).findFirst().orElseThrow();
        var spans = traces.trace(tenant, search.traceId()).orElseThrow().spans();
        assertThat(span(spans, "search").attributes()).containsKey("search.results").containsKey("permissions.checked");
    }

    @Test
    void filtersFindFailuresSlowRequestsAndARequestById() {
        var request = ask(w.a, "ana");
        var tenant = w.a.ref("ana").tenantId();
        assertThat(traces.recent(tenant, new RequestTraces.Filter(null, null, false, false, null, request.requestId()), 10))
                .extracting(RequestTraces.Request::traceId).containsExactly(request.traceId());
        assertThat(traces.recent(tenant, new RequestTraces.Filter(null, null, false, false, null, request.traceId()), 10))
                .hasSize(1);
        assertThat(traces.recent(tenant, new RequestTraces.Filter(null, null, true, false, null, request.traceId()), 10))
                .isEmpty();
        assertThat(traces.recent(tenant, new RequestTraces.Filter(null, null, false, false, 3_600_000L, null), 10))
                .isEmpty();
        assertThat(traces.recent(tenant, new RequestTraces.Filter(null, w.b.ref("bea").userId(), false, false, null,
                null), 10)).isEmpty();
    }

    private static RequestTraces.Span span(RequestTraces.Trace trace, String name) {
        return span(trace.spans(), name);
    }

    private static RequestTraces.Span span(List<RequestTraces.Span> spans, String name) {
        return spans.stream().filter(s -> s.name().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError(name + " not in " + spans.stream().map(s -> s.name()).toList()));
    }

    @Test
    void requestsOlderThanTheRetentionAreDeleted() {
        var tenant = w.a.ref("ana").tenantId();
        var request = ask(w.a, "ana");
        String old = "0123456789abcdef0123456789abcdef";
        jdbc.sql("""
                INSERT INTO trace_span (tenant_id, trace_id, span_id, is_root, name, started_at, duration_us)
                VALUES (?, ?, '0123456789abcdef', true, 'http get /old', now() - interval '8 days', 1000)""")
                .params(tenant, old).update();
        assertThat(traces.trace(tenant, old)).isPresent();
        traces.purge();
        assertThat(traces.trace(tenant, old)).isEmpty();
        assertThat(traces.trace(tenant, request.traceId())).isPresent();
    }
}
