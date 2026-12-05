package com.teambrain.agents;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.AdminTokens;
import com.teambrain.IntegrationTest;
import com.teambrain.answers.ChatProvider;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.Documents;
import com.teambrain.graph.GraphProcessing;
import com.teambrain.identity.IdentityImport;
import com.teambrain.indexing.IndexingService;
import com.teambrain.observability.RequestTraces;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/**
 * Agent runs, summaries and the model planner in Admin → Requests: their plan, tools and every model
 * call are steps of the request, and each model call's tokens are recorded under its purpose.
 */
@IntegrationTest
@AutoConfigureMockMvc
@Import({ConnectorTestSupport.class, AgentTracesTests.Model.class})
@TestPropertySource(properties = {"teambrain.answers.provider=ollama", "teambrain.agents.model-planner=true"})
class AgentTracesTests {

    static final String MODEL = "fake-llm";

    /** A model that plans (a prompt without sources) and otherwise quotes the first sentence of each source. */
    @TestConfiguration
    static class Model {
        @Bean
        @Primary
        ChatProvider fakeModel() {
            return new ChatProvider() {
                @Override
                public String model() {
                    return MODEL;
                }

                @Override
                public String generate(Grounding g) {
                    if (g.sources().isEmpty()) {
                        return "{\"calls\": [{\"tool\": \"SearchDocuments\", \"query\": \"reporting pipeline delay\"},"
                                + " {\"tool\": \"FindExperts\", \"query\": \"reporting pipeline\"}]}";
                    }
                    if (g.sources().stream().allMatch(s -> s.id().startsWith("N"))) {
                        return g.sources().stream().map(Source::text).collect(Collectors.joining("\n"));
                    }
                    return g.sources().stream().map(s -> s.text().split("(?<=\\.)\\s")[0] + " [" + s.id() + "]")
                            .collect(Collectors.joining("\n"));
                }
            };
        }
    }

    @Autowired
    MockMvcTester mvc;
    @Autowired
    IdentityImport identity;
    @Autowired
    Documents documents;
    @Autowired
    IndexingService indexing;
    @Autowired
    GraphProcessing processing;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    RequestTraces traces;

    AgentWorld w;

    @BeforeEach
    void setUp() {
        w = new AgentWorld(identity, documents, indexing, processing, jdbc);
    }

    // runs the agent over HTTP and returns the stored trace of that request
    RequestTraces.Trace run(String request) {
        var result = mvc.post().uri("/api/v1/agent/tasks").contentType(MediaType.APPLICATION_JSON)
                .content("{\"request\":\"" + request + "\"}")
                .with(AdminTokens.employee(w.a.slug, w.a.ref("aadi").userId().toString())).exchange();
        assertThat(result).hasStatusOk();
        String requestId = result.getResponse().getHeader("X-Request-Id");
        return Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(200)).until(() -> {
            var found = traces.recent(w.a.id, new RequestTraces.Filter(null, null, false, false, null, requestId), 1);
            return found.isEmpty() ? null : traces.trace(w.a.id, found.getFirst().traceId()).orElse(null);
        }, t -> t != null && t.spans().stream().anyMatch(s -> s.name().equals("agent run")));
    }

    static List<RequestTraces.Span> named(RequestTraces.Trace t, String name) {
        return t.spans().stream().filter(s -> s.name().equals(name)).toList();
    }

    static RequestTraces.Span one(RequestTraces.Trace t, String name) {
        var found = named(t, name);
        assertThat(found).as(name + " in " + t.spans().stream().map(RequestTraces.Span::name).toList()).isNotEmpty();
        return found.getFirst();
    }

    List<String> usageFeatures() {
        return jdbc.sql("SELECT feature FROM ai_usage WHERE tenant_id = ? AND user_id = ? ORDER BY occurred_at")
                .params(w.a.id, w.a.ref("aadi").userId()).query(String.class).list();
    }

    @Test
    void aModelPlannedRunShowsThePlanItsToolsAndBothModelCalls() {
        var t = run("Could you look into what people have been saying lately regarding the nightly reporting pipeline");

        var agent = one(t, "agent run");
        assertThat(agent.attributes()).containsEntry("agent.intent", "planned").containsEntry("agent.status", "answered");
        var plan = one(t, "plan");
        assertThat(plan.parentId()).isEqualTo(agent.spanId());
        assertThat(plan.attributes()).containsEntry("agent.planner", "model").containsEntry("agent.planned_calls", 2);
        // the planner's own model call happens inside the plan step
        var calls = named(t, RequestTraces.LLM_CALL);
        var planner = calls.stream().filter(c -> "planner".equals(c.attributes().get("llm.purpose"))).findFirst().orElseThrow();
        assertThat(planner.parentId()).isEqualTo(plan.spanId());
        assertThat(planner.attributes()).containsEntry("llm.model", MODEL).containsEntry("llm.outcome", "ok")
                .containsEntry("llm.sources", 0);
        // each tool is a step of the run, run on a tool thread but still under it
        var tools = t.spans().stream().filter(s -> s.name().startsWith("tool ")).toList();
        assertThat(tools).extracting(RequestTraces.Span::name).contains("tool SearchDocuments", "tool FindExperts");
        assertThat(tools).allSatisfy(s -> {
            assertThat(s.parentId()).isEqualTo(agent.spanId());
            assertThat(s.attributes()).containsEntry("tool.status", "completed").containsEntry("tool.risk", "read");
        });
        // then the answer, written by the model from what the tools found
        var answer = calls.stream().filter(c -> "agent".equals(c.attributes().get("llm.purpose"))).findFirst().orElseThrow();
        assertThat(answer.attributes()).containsKey("llm.prompt_tokens").containsKey("llm.first_token_ms");
        assertThat(one(t, "answer").attributes()).containsEntry("answer.kind", "agent");

        // both calls' tokens are recorded under their purpose (the planner's used to be refused by the database)
        assertThat(usageFeatures()).containsSubsequence("planner", "agent");
    }

    @Test
    void aSummaryShowsOneModelCallPerBatchAndRecordsItsTokens() {
        var t = run("Summarize everything about the reporting pipeline");

        var summary = one(t, "summary");
        assertThat(summary.attributes()).containsEntry("answer.kind", "summary").containsEntry("answer.status", "answered")
                .containsKey("summary.passages");
        int batches = ((Number) summary.attributes().get("summary.batches")).intValue();
        var calls = named(t, RequestTraces.LLM_CALL);
        assertThat(calls).isNotEmpty().allSatisfy(c -> assertThat(c.attributes()).containsEntry("llm.purpose", "summary"));
        // one call per batch, plus one to combine the notes when there were several
        assertThat(calls).hasSize(batches > 1 ? batches + 1 : batches);
        assertThat(calls).allSatisfy(c -> assertThat(c.parentId()).isEqualTo(summary.spanId()));
        assertThat(one(t, "agent run").attributes()).containsEntry("agent.intent", "summarize");

        assertThat(usageFeatures()).hasSize(calls.size()).containsOnly("summary");
    }

    @Test
    void aRuleBasedRunNeedsNoPlannerCall() {
        var t = run("Who knows about the reporting pipeline?");
        assertThat(one(t, "plan").attributes()).containsEntry("agent.planner", "rules");
        assertThat(named(t, RequestTraces.LLM_CALL)).noneMatch(c -> "planner".equals(c.attributes().get("llm.purpose")));
        assertThat(usageFeatures()).doesNotContain("planner");
    }
}
