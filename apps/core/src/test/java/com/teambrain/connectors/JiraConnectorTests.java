package com.teambrain.connectors;

import static com.teambrain.connectors.fakes.ConnectorFixtures.doc;
import static com.teambrain.connectors.fakes.ConnectorFixtures.live;
import static com.teambrain.connectors.fakes.FakeJira.comment;
import static com.teambrain.connectors.fakes.FakeJira.holder;
import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.fakes.FakeJira;
import com.teambrain.connectors.fakes.FakeSources;
import com.teambrain.documents.internal.ObjectStore;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
@Import({ConnectorTestSupport.class, FakeSources.class})
class JiraConnectorTests {

    @Autowired
    ConnectorService connectors;

    @Autowired
    Webhooks webhooks;

    @Autowired
    Tenants tenants;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ObjectStore objects;

    FakeJira jira;
    Tenant tenant;
    ConnectorView connector;

    @BeforeEach
    void setUp() {
        FakeSources.API.reset();
        jira = new FakeJira();
        jira.install(FakeSources.API);
        tenant = ConnectorTestSupport.newTenant(tenants);
        connector = connectors.create(new CreateConnector(tenant.slug(), "jira", "Jira",
                Map.of("siteUrl", FakeSources.API.base() + FakeJira.PREFIX, "email", jira.email, "pageSize", 1),
                Map.of("apiToken", jira.token, "webhookSecret", "jira-hook"), true, null));

        jira.browseHolders.put("ENG", List.of(holder("group", "g-dev"), holder("projectRole", "10"),
                holder("reporter", null), holder("applicationRole", null)));
        jira.roleActors.put("10", List.of(Map.of("actorUser", Map.of("accountId", "u-role")),
                Map.of("actorGroup", Map.of("groupId", "g-qa"))));
        jira.groups.put("g-dev", List.of("u-a", "u-c"));
        jira.groups.put("g-qa", List.of("u-q"));
        jira.groups.put("g-sec", List.of("u-a", "u-b"));
        jira.levelHolders.put("100", List.of(holder("group", "g-sec")));

        var open = jira.issue("1001", "ENG-1", "ENG", "Login broken");
        open.comments.add(comment("Ann", "Repro on staging", null));
        open.comments.add(comment("Sec", "contains customer data", "Administrators"));
        jira.issue("1002", "ENG-2", "ENG", "Payment leak").securityLevel = "100";
    }

    Map<String, Object> row(String id) {
        return doc(jdbc, tenant.id(), "jira", id);
    }

    String t() {
        return tenant.slug();
    }

    @Test
    void browseHoldersBecomePrincipalsAndApplicationRolesGrantNobody() {
        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().pages()).isGreaterThanOrEqualTo(2);
        assertThat(row("1001").get("acl")).isEqualTo("[\"i:" + t() + ":jira:u-rep\", \"i:" + t() + ":jira:u-role\", "
                + "\"s:" + t() + ":jira:application-role:any\", \"s:" + t() + ":jira:g-dev\", \"s:" + t() + ":jira:g-qa\"]");
        String content = new String(objects.get((String) row("1001").get("object_key")), StandardCharsets.UTF_8);
        assertThat(content).contains("ENG-1: Login broken").contains("Steps to reproduce").contains("Repro on staging")
                .doesNotContain("customer data");
        assertThat((String) row("1001").get("metadata")).contains("\"restrictedCommentsOmitted\": 1")
                .contains("\"status\": \"In Progress\"").contains("\"labels\": [\"backend\"]");
        assertThat((String) row("1001").get("url")).endsWith("/browse/ENG-1");
    }

    @Test
    void securityLevelIsIntersectedWithProjectAccess() {
        connectors.syncNow(connector.id());
        // project: g-dev {u-a, u-c}, g-qa {u-q}, u-role, reporter u-rep; level: g-sec {u-a, u-b}
        assertThat(row("1002").get("acl")).isEqualTo("[\"i:" + t() + ":jira:u-a\"]");
        assertThat((String) row("1002").get("metadata")).contains("securityLevel");
    }

    @Test
    void unreadablePermissionSchemeQuarantinesTheProject() {
        jira.schemeForbidden.add("ENG");
        var result = connectors.syncNow(connector.id());
        assertThat(result.stats().quarantined()).isEqualTo(2);
        assertThat(row("1001").get("permission_state")).isEqualTo("incomplete");
        assertThat(row("1001").get("acl")).isEqualTo("[]");
    }

    @Test
    void applicationRoleIsTenantWideOnlyWhenConfigured() {
        connectors.update(connector.id(), new UpdateConnector(null, Map.of("siteUrl", FakeSources.API.base()
                + FakeJira.PREFIX, "email", jira.email, "pageSize", 1, "applicationRoleAccess", "tenant"), null, null, null,
                false, false));
        connectors.syncNow(connector.id());
        assertThat((String) row("1001").get("acl")).contains("\"t:" + t() + ":all\"");
        // the secured issue is still limited to its level: everyone ∩ g-sec = g-sec
        assertThat(row("1002").get("acl")).isEqualTo("[\"s:" + t() + ":jira:g-sec\"]");
    }

    @Test
    void secondSyncIsANoOpAndUpdatesAreApplied() {
        connectors.syncNow(connector.id());
        assertThat(connectors.syncNow(connector.id()).stats().changed()).isZero();

        var i = jira.issues.get("1001");
        i.summary = "Login broken on Safari";
        i.updated = Instant.parse("2026-01-01T11:00:00Z");
        var result = connectors.syncNow(connector.id());

        assertThat(result.stats().updated()).isEqualTo(1);
        assertThat(row("1001").get("title")).isEqualTo("ENG-1: Login broken on Safari");
    }

    @Test
    void deletedIssueWebhookAndReconcile() {
        connectors.syncNow(connector.id());
        jira.issues.remove("1001");
        String body = "{\"webhookEvent\":\"jira:issue_deleted\",\"issue\":{\"id\":\"1001\",\"key\":\"ENG-1\"}}";
        var headers = new HashMap<String, String>();
        headers.put("x-hub-signature", "sha256=" + Webhooks.hmac("jira-hook", body.getBytes(StandardCharsets.UTF_8)));
        assertThat(webhooks.receive(connector.id(), headers, body.getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(200);
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> Boolean.TRUE.equals(row("1001").get("deleted")));

        // no webhook for this one: reconcile finds it
        jira.issues.remove("1002");
        Awaitility.await().atMost(Duration.ofSeconds(10))
                .until(() -> !"running".equals(connectors.get(connector.id()).sync().status()));
        var reconcile = connectors.syncNow(connector.id(), true);
        assertThat(reconcile.stats().deleted()).isEqualTo(1);
        assertThat(live(jdbc, tenant.id(), "jira")).isZero();
    }

    @Test
    void rateLimitedSearchIsRetried() {
        jira.rateLimitNext.set(2);
        var result = connectors.syncNow(connector.id());
        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().rateLimited()).isEqualTo(2);
        assertThat(live(jdbc, tenant.id(), "jira")).isEqualTo(2);
    }

    @Test
    void groupMembersAreStoredAsSourceMemberships() {
        connectors.syncNow(connector.id());
        var members = jdbc.sql("""
                SELECT member_source_id FROM source_membership WHERE tenant_id = ? AND source = 'jira'
                  AND group_source_id = 'g-sec' ORDER BY 1""").param(tenant.id()).query(String.class).list();
        assertThat(members).containsExactly("u-a", "u-b");
    }
}
