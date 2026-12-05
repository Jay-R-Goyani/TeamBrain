package com.teambrain.agents;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.agents.ActionService.ActionView;
import com.teambrain.agents.internal.ActionRepository.EvidenceRef;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.connectors.CreateConnector;
import com.teambrain.connectors.fakes.FakeJira;
import com.teambrain.connectors.fakes.FakeSources;
import com.teambrain.documents.Documents;
import com.teambrain.graph.GraphProcessing;
import com.teambrain.identity.IdentityImport;
import com.teambrain.indexing.IndexingService;
import com.teambrain.observability.RequestTraces;
import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

/**
 * action-mode live: an approved Jira proposal is created in Jira through the workspace's own Jira
 * connection (here the fake Jira API), exactly once, and a refusal reaches the approver in words.
 */
@IntegrationTest
@Import({ConnectorTestSupport.class, FakeSources.class})
@TestPropertySource(properties = "teambrain.agents.action-mode=live")
class LiveActionTests {

    @Autowired
    IdentityImport identity;
    @Autowired
    Documents documents;
    @Autowired
    IndexingService indexing;
    @Autowired
    GraphProcessing processing;
    @Autowired
    ActionService actions;
    @Autowired
    ConnectorService connectors;
    @Autowired
    List<ActionExecutor> executors;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    Traces traces;
    @Autowired
    RequestTraces requests;
    @Autowired
    MeterRegistry meters;

    AgentWorld w;
    FakeJira jira;

    @BeforeEach
    void setUp() {
        FakeSources.API.reset();
        w = new AgentWorld(identity, documents, indexing, processing, jdbc);
        jira = new FakeJira();
        jira.install(FakeSources.API);
        connectors.create(new CreateConnector(w.a.slug, "jira", "Jira", Map.of("siteUrl",
                FakeSources.API.base() + FakeJira.PREFIX, "email", jira.email, "projects", List.of("OPS")),
                Map.of("apiToken", jira.token), true, null));
    }

    ActionView propose(Map<String, Object> payload) {
        var user = w.a.user("aadi");
        UUID task = jdbc.sql("INSERT INTO agent_task (tenant_id, user_id, request, intent, status) VALUES (?, ?, 'test', 'test', 'completed') RETURNING id")
                .params(w.a.id, user.ref().userId()).query(UUID.class).single();
        return actions.propose(user, task, null, null, "create_jira_issue", "Create Jira issue: test", "because", "one issue",
                payload, List.of(new EvidenceRef(w.a.doc("rep-status"), "Reporting Pipeline delay — status update")));
    }

    @Test
    void anApprovedIssueIsCreatedInJiraOnce() {
        var proposed = propose(Map.of("summary", "Fix the nightly run", "description", "It is late.\nSee the RCA.",
                "priority", "High"));
        var done = actions.approve(w.a.user("aadi"), false, proposed.id(), proposed.payloadHash());

        assertThat(done.status()).isEqualTo("completed");
        assertThat(done.executionMode()).isEqualTo("live");
        assertThat(jira.createdIssues).hasSize(1);
        var created = jira.createdIssues.getFirst();
        assertThat(done.result()).containsEntry("issueKey", created.key).containsEntry("mode", "live");
        assertThat((String) done.result().get("url")).endsWith("/browse/" + created.key);
        // the configured project when the payload names none; the marker label ties the issue to this approval
        assertThat(created.project).isEqualTo("OPS");
        assertThat(created.labels).contains("teambrain").anyMatch(l -> l.startsWith("teambrain-"));
        assertThat(created.created).containsEntry("summary", "Fix the nightly run");
        assertThat(created.created.get("priority")).isEqualTo(Map.of("name", "High"));
    }

    @Test
    void aRetryOfTheSameApprovalFindsTheIssueInsteadOfCreatingAnother() {
        var live = executors.stream().filter(e -> e.type().equals("create_jira_issue")).findFirst().orElseThrow();
        assertThat(live.mode()).isEqualTo("live");
        UUID action = UUID.randomUUID();
        var payload = new HashMap<String, Object>(Map.of("projectKey", "OPS", "issueType", "Task", "summary", "Once only",
                "description", "d"));
        var first = live.execute(w.a.id, action, payload);
        var again = live.execute(w.a.id, action, payload);
        assertThat(jira.createdIssues).hasSize(1);
        assertThat(again.result().get("issueKey")).isEqualTo(first.result().get("issueKey"));
        assertThat(again.result()).containsKey("note");
    }

    @Test
    void aProjectWithoutThePriorityFieldStillGetsTheIssue() {
        jira.rejectPriority = true;
        var proposed = propose(Map.of("summary", "No priority here", "description", "d", "priority", "High"));
        assertThat(actions.approve(w.a.user("aadi"), false, proposed.id(), proposed.payloadHash()).status())
                .isEqualTo("completed");
        assertThat(jira.createdIssues.getFirst().created).doesNotContainKey("priority");
    }

    @Test
    void aRefusalIsRecordedInWordsAndNothingIsCreated() {
        jira.createFailsWith = 403;
        var proposed = propose(Map.of("summary", "Not allowed", "description", "d"));
        var failed = actions.approve(w.a.user("aadi"), false, proposed.id(), proposed.payloadHash());
        assertThat(failed.status()).isEqualTo("failed");
        assertThat(failed.error()).contains("jira").doesNotContain(jira.token);
        assertThat(jira.createdIssues).isEmpty();
    }

    @Test
    void slackDraftsAreStillOnlySaved() {
        var slack = executors.stream().filter(e -> e.type().equals("draft_slack_message")).findFirst().orElseThrow();
        assertThat(slack.mode()).isEqualTo("simulated");
    }

    double live(String outcome) {
        var c = meters.find("teambrain.actions.live").tag("outcome", outcome).counter();
        return c == null ? 0 : c.count();
    }

    // an approval as one request of the approver, so its steps are kept like any request's
    RequestTraces.Trace traced(Runnable approval) {
        String traceId;
        try (var request = traces.step("test approval")) {
            request.tag("test", true);
            traceId = traces.traceId();
            traces.identify(w.a.id, w.a.ref("aadi").userId());
            approval.run();
        }
        return Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> requests.trace(w.a.id, traceId).orElse(null),
                t -> t != null && t.spans().stream().anyMatch(sp -> sp.name().equals("jira create issue")));
    }

    static RequestTraces.Span jiraStep(RequestTraces.Trace t) {
        return t.spans().stream().filter(sp -> sp.name().equals("jira create issue")).findFirst().orElseThrow();
    }

    @Test
    void creatingTheIssueIsAStepOfTheApprovalAndIsCounted() {
        double created = live("created");
        double existing = live("existing");
        double refused = live("refused");

        var proposed = propose(Map.of("summary", "Traced issue", "description", "d"));
        var trace = traced(() -> actions.approve(w.a.user("aadi"), false, proposed.id(), proposed.payloadHash()));
        var step = jiraStep(trace);
        assertThat(step.attributes()).containsEntry("action.mode", "live").containsEntry("action.outcome", "created")
                .containsEntry("jira.issue", jira.createdIssues.getFirst().key);
        assertThat(step.error()).isFalse();
        // under the approval's execution step, though it ran on the executor's thread
        var execution = trace.spans().stream().filter(sp -> sp.name().equals("execute action")).findFirst().orElseThrow();
        assertThat(step.parentId()).isEqualTo(execution.spanId());
        assertThat(execution.attributes()).containsEntry("action.type", "create_jira_issue")
                .containsEntry("action.outcome", "executed");
        assertThat(step.attributes().toString()).doesNotContain("Traced issue");
        assertThat(live("created")).isEqualTo(created + 1);

        // the same approval again finds the issue: counted as existing, nothing new created
        var executor = executors.stream().filter(e -> e.type().equals("create_jira_issue")).findFirst().orElseThrow();
        UUID action = UUID.randomUUID();
        var payload = new HashMap<String, Object>(Map.of("projectKey", "OPS", "issueType", "Task", "summary", "s",
                "description", "d"));
        executor.execute(w.a.id, action, payload);
        executor.execute(w.a.id, action, payload);
        assertThat(live("existing")).isEqualTo(existing + 1);

        jira.createFailsWith = 403;
        var denied = propose(Map.of("summary", "Refused", "description", "d"));
        var failedTrace = traced(() -> actions.approve(w.a.user("aadi"), false, denied.id(), denied.payloadHash()));
        assertThat(jiraStep(failedTrace).error()).isTrue();
        assertThat(jiraStep(failedTrace).attributes()).containsEntry("error", "refused");
        assertThat(live("refused")).isEqualTo(refused + 1);
    }
}
