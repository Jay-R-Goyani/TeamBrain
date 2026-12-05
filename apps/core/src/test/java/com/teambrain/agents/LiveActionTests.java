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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
}
