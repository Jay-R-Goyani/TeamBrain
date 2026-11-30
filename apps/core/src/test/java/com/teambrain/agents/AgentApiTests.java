package com.teambrain.agents;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.AdminTokens;
import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.Documents;
import com.teambrain.graph.GraphProcessing;
import com.teambrain.identity.IdentityImport;
import com.teambrain.indexing.IndexingService;
import java.util.UUID;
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
import tools.jackson.databind.json.JsonMapper;

/** The agent and action HTTP contract: authentication, validation, ownership, problem details. */
@IntegrationTest
@AutoConfigureMockMvc
@Import(ConnectorTestSupport.class)
class AgentApiTests {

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
    JsonMapper json;

    AgentWorld w;

    @BeforeEach
    void setUp() {
        w = new AgentWorld(identity, documents, indexing, processing, jdbc);
    }

    RequestPostProcessor as(AgentWorld.Company c, String first) {
        return AdminTokens.employee(c.slug, c.ref(first).userId().toString());
    }

    @Test
    void aRunProposesAnActionThatOnlyTheRequesterCanApproveWithTheRightHash() throws Exception {
        var run = mvc.post().uri("/api/v1/agent/tasks").contentType(MediaType.APPLICATION_JSON)
                .content("{\"request\":\"Create a Jira task for the reporting pipeline issue.\"}").with(as(w.a, "aadi")).exchange();
        assertThat(run).hasStatusOk();
        var body = assertThat(run).bodyJson();
        body.extractingPath("$.taskId").isNotNull();
        body.extractingPath("$.activities[0].text").isEqualTo("Understanding your request");
        body.extractingPath("$.actions[0].status").isEqualTo("awaiting_approval");
        body.extractingPath("$.actions[0].type").isEqualTo("create_jira_issue");
        var tree = json.readTree(run.getResponse().getContentAsString());
        String id = tree.path("actions").path(0).path("id").asString();
        String hash = tree.path("actions").path(0).path("payloadHash").asString();
        String conversation = tree.path("conversationId").asString();

        // the proposal is listed with its conversation, for the requester only
        assertThat(mvc.get().uri("/api/v1/agent/actions?conversationId={c}", conversation).with(as(w.a, "aadi")).exchange())
                .hasStatusOk().bodyJson().extractingPath("$[0].id").isEqualTo(id);
        assertThat(mvc.get().uri("/api/v1/agent/actions/{id}", id).with(as(w.a, "shaurya")).exchange()).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.get().uri("/api/v1/agent/actions/{id}", id).with(as(w.b, "bea")).exchange()).hasStatus(HttpStatus.NOT_FOUND);

        // a wrong hash: conflict with the current state attached
        var stale = mvc.post().uri("/api/v1/agent/actions/{id}/approve", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"payloadHash\":\"deadbeef\"}").with(as(w.a, "aadi")).exchange();
        assertThat(stale).hasStatus(HttpStatus.CONFLICT).bodyJson().extractingPath("$.action.status").isEqualTo("awaiting_approval");
        // someone else: not found, nothing executed
        assertThat(mvc.post().uri("/api/v1/agent/actions/{id}/approve", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"payloadHash\":\"" + hash + "\"}").with(as(w.a, "shaurya")).exchange()).hasStatus(HttpStatus.NOT_FOUND);
        // the requester, with the hash they saw
        var approved = mvc.post().uri("/api/v1/agent/actions/{id}/approve", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"payloadHash\":\"" + hash + "\"}").with(as(w.a, "aadi")).exchange();
        assertThat(approved).hasStatusOk();
        assertThat(approved).bodyJson().extractingPath("$.status").isEqualTo("completed");
        assertThat(approved).bodyJson().extractingPath("$.executionMode").isEqualTo("simulated");
        // again: conflict, still executed once
        assertThat(mvc.post().uri("/api/v1/agent/actions/{id}/approve", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"payloadHash\":\"" + hash + "\"}").with(as(w.a, "aadi")).exchange()).hasStatus(HttpStatus.CONFLICT);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE action = 'action.executed' AND subject_id = ?").param(id)
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void inputsAreValidatedAndErrorsAreProblemDetails() {
        assertThat(mvc.post().uri("/api/v1/agent/tasks").contentType(MediaType.APPLICATION_JSON).content("{\"request\":\"  \"}")
                .with(as(w.a, "aadi")).exchange()).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.post().uri("/api/v1/agent/tasks").contentType(MediaType.APPLICATION_JSON)
                .content("{\"request\":\"hi\",\"conversationId\":\"" + UUID.randomUUID() + "\"}").with(as(w.a, "aadi")).exchange())
                .hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.get().uri("/api/v1/agent/tasks/{id}", UUID.randomUUID()).with(as(w.a, "aadi")).exchange()).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.post().uri("/api/v1/agent/tasks/{id}/cancel", UUID.randomUUID()).with(as(w.a, "aadi")).exchange())
                .hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.get().uri("/api/v1/agent/tools").exchange()).hasStatus(HttpStatus.UNAUTHORIZED);
        assertThat(mvc.get().uri("/api/v1/agent/tools").with(AdminTokens.employee(w.a.slug, UUID.randomUUID().toString())).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
        var tools = mvc.get().uri("/api/v1/agent/tools").with(as(w.a, "aadi")).exchange();
        assertThat(tools).hasStatusOk().bodyJson().extractingPath("$[*].name").asArray().contains("SearchDocuments", "FindExperts",
                "ProposeAction");
        assertThat(tools).bodyJson().extractingPath("$[*].risk").asArray().containsOnly("read", "propose");
    }

    @Test
    void theStreamSendsTaskActivitiesAndTheAnswer() throws Exception {
        var response = mvc.post().uri("/api/v1/agent/tasks/stream").contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM).content("{\"request\":\"Who can help with the reporting pipeline?\"}")
                .with(as(w.a, "aadi")).exchange();
        assertThat(response).hasStatusOk();
        String body = response.getResponse().getContentAsString();
        assertThat(body).contains("event:task").contains("event:activity").contains("Finding people with relevant experience")
                .contains("event:answer").contains("\"taskId\"");
    }

    @Test
    void workspaceAdminsSeeAgentStatusAndTheAuditTrail() {
        mvc.post().uri("/api/v1/agent/tasks").contentType(MediaType.APPLICATION_JSON)
                .content("{\"request\":\"Who knows Airflow?\"}").with(as(w.a, "aadi")).exchange();
        var admin = AdminTokens.workspaceAdmin(w.a.slug, w.a.ref("isha").userId().toString());
        var status = mvc.get().uri("/api/v1/workspace/agents").with(admin).exchange();
        assertThat(status).hasStatusOk().bodyJson().extractingPath("$.limits.actionMode").isEqualTo("simulated");
        assertThat(status).bodyJson().extractingPath("$.tasksLast24h.completed").asNumber().satisfies(n -> assertThat(n.intValue()).isPositive());
        var trail = mvc.get().uri("/api/v1/workspace/audit?category=agent").with(admin).exchange();
        assertThat(trail).hasStatusOk().bodyJson().extractingPath("$[*].action").asArray().contains("agent.task_completed");
        assertThat(trail).bodyJson().extractingPath("$[0].actorName").isEqualTo("Aadi Naik");
        assertThat(mvc.get().uri("/api/v1/workspace/audit?category=nope").with(admin).exchange()).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.get().uri("/api/v1/workspace/audit").with(as(w.a, "aadi")).exchange()).hasStatus(HttpStatus.FORBIDDEN);
        // another company's admin sees their own (empty) trail, never this one's
        var other = AdminTokens.workspaceAdmin(w.b.slug, w.b.ref("bea").userId().toString());
        assertThat(mvc.get().uri("/api/v1/workspace/audit?category=agent").with(other).exchange()).hasStatusOk().bodyJson()
                .extractingPath("$").asArray().isEmpty();
    }

    @Test
    void workspaceAdminsSeeTheirAiUsageAndOnlyTheirs() {
        mvc.post().uri("/api/v1/agent/tasks").contentType(MediaType.APPLICATION_JSON)
                .content("{\"request\":\"Why is the reporting pipeline delayed?\"}").with(as(w.a, "aadi")).exchange();
        var admin = AdminTokens.workspaceAdmin(w.a.slug, w.a.ref("isha").userId().toString());
        var usage = mvc.get().uri("/api/v1/workspace/usage?days=7").with(admin).exchange();
        assertThat(usage).hasStatusOk().bodyJson().extractingPath("$.calls").asNumber()
                .satisfies(n -> assertThat(n.intValue()).isPositive());
        assertThat(usage).bodyJson().extractingPath("$.promptTokens").asNumber().satisfies(n -> assertThat(n.longValue()).isPositive());
        // the extractive test model reports no counts: they are estimated, and say so
        assertThat(usage).bodyJson().extractingPath("$.byModel[0].estimatedCalls").asNumber()
                .satisfies(n -> assertThat(n.intValue()).isPositive());
        // no question or answer text in the usage data
        assertThat(usage).body().asString().doesNotContain("reporting pipeline");
        assertThat(mvc.get().uri("/api/v1/workspace/usage").with(as(w.a, "aadi")).exchange()).hasStatus(HttpStatus.FORBIDDEN);
        var other = AdminTokens.workspaceAdmin(w.b.slug, w.b.ref("bea").userId().toString());
        assertThat(mvc.get().uri("/api/v1/workspace/usage").with(other).exchange()).hasStatusOk().bodyJson()
                .extractingPath("$.calls").asNumber().satisfies(n -> assertThat(n.intValue()).isZero());
    }
}
