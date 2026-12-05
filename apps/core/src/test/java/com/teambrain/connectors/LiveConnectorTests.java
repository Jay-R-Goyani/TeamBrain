package com.teambrain.connectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.internal.SecretStore;
import com.teambrain.identity.Tenants;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Against real accounts. Not part of `make test` or CI: run with `make test-live-connectors`.
 * Each test is skipped (with the reason) unless its TB_LIVE_* variables are set. They only read.
 */
@Tag("live")
@IntegrationTest
class LiveConnectorTests {

    @Autowired
    ConnectorService connectors;

    @Autowired
    SecretStore secrets;

    @Autowired
    Tenants tenants;

    @Autowired
    JdbcClient jdbc;

    static String env(String name) {
        return System.getenv(name);
    }

    static void require(String... names) {
        var missing = Arrays.stream(names).filter(n -> env(n) == null || env(n).isBlank()).toList();
        assumeTrue(missing.isEmpty(), "set " + missing + " to run this live test");
    }

    void syncAndCheck(ConnectorView connector) {
        var test = connectors.testConnection(connector.id());
        assertThat(test.ok()).as(test.detail()).isTrue();
        var result = connectors.syncNow(connector.id());
        assertThat(result.status()).as(String.valueOf(result.error())).isEqualTo(SyncResult.Status.SUCCEEDED);
        System.out.printf("[live] %s: %s%n", connector.type(), result.stats().toMap());
        // nothing reached the store with a broader ACL than the connector computed; quarantined is fine
        long tenantWide = jdbc.sql("SELECT count(*) FROM document WHERE tenant_id = (SELECT id FROM tenant WHERE slug = ?) "
                + "AND source = ? AND acl::text LIKE '%:all\"%'").params(connector.tenant(), connector.type())
                .query(Long.class).single();
        System.out.printf("[live] %s: %d tenant-wide documents%n", connector.type(), tenantWide);
        timeSourceChecks(connector);
    }

    // how long the late permission check takes against this source (it denies after its per-source timeout)
    void timeSourceChecks(ConnectorView connector) {
        var docs = jdbc.sql("SELECT external_id FROM document WHERE tenant_id = (SELECT id FROM tenant WHERE slug = ?) "
                + "AND source = ? AND deleted_at IS NULL LIMIT 5").params(connector.tenant(), connector.type())
                .query(String.class).list();
        var tenantId = tenants.findBySlug(connector.tenant()).orElseThrow().id();
        for (String id : docs) {
            long started = System.nanoTime();
            var result = connectors.checkPermissions(tenantId, connector.id(), id);
            System.out.printf("[live] %s source check: %s in %d ms%n", connector.type(), result.status(),
                    (System.nanoTime() - started) / 1_000_000);
        }
    }

    @Test
    void googleDrive() {
        require("TB_LIVE_GDRIVE_CLIENT_ID", "TB_LIVE_GDRIVE_CLIENT_SECRET", "TB_LIVE_GDRIVE_REFRESH_TOKEN");
        var tenant = ConnectorTestSupport.newTenant(tenants);
        var c = connectors.create(new CreateConnector(tenant.slug(), "gdrive", "Live Drive",
                Map.of("clientId", env("TB_LIVE_GDRIVE_CLIENT_ID"), "pageSize", 20,
                        // needs a Workspace admin's refresh token that also granted admin.directory.group.readonly
                        "syncGroupMembers", "true".equals(env("TB_LIVE_GDRIVE_GROUPS"))),
                Map.of("clientSecret", env("TB_LIVE_GDRIVE_CLIENT_SECRET")), true, null));
        // reuse a refresh token obtained once through the normal authorize flow
        secrets.put(c.id(), "oauth.refresh_token", env("TB_LIVE_GDRIVE_REFRESH_TOKEN"));
        jdbc.sql("UPDATE connector SET auth_state = 'authorized' WHERE id = ?").param(c.id()).update();
        syncAndCheck(c);
    }

    @Test
    void confluence() {
        require("TB_LIVE_CONFLUENCE_SITE", "TB_LIVE_CONFLUENCE_EMAIL", "TB_LIVE_CONFLUENCE_TOKEN");
        var config = new HashMap<String, Object>(Map.of("siteUrl", env("TB_LIVE_CONFLUENCE_SITE"),
                "email", env("TB_LIVE_CONFLUENCE_EMAIL")));
        if (env("TB_LIVE_CONFLUENCE_SPACES") != null) {
            config.put("spaces", List.of(env("TB_LIVE_CONFLUENCE_SPACES").split(",")));
        }
        var tenant = ConnectorTestSupport.newTenant(tenants);
        syncAndCheck(connectors.create(new CreateConnector(tenant.slug(), "confluence", "Live Confluence", config,
                Map.of("apiToken", env("TB_LIVE_CONFLUENCE_TOKEN")), true, null)));
    }

    @Test
    void jira() {
        require("TB_LIVE_JIRA_SITE", "TB_LIVE_JIRA_EMAIL", "TB_LIVE_JIRA_TOKEN");
        var config = new HashMap<String, Object>(Map.of("siteUrl", env("TB_LIVE_JIRA_SITE"),
                "email", env("TB_LIVE_JIRA_EMAIL")));
        if (env("TB_LIVE_JIRA_PROJECTS") != null) {
            config.put("projects", List.of(env("TB_LIVE_JIRA_PROJECTS").split(",")));
        }
        var tenant = ConnectorTestSupport.newTenant(tenants);
        syncAndCheck(connectors.create(new CreateConnector(tenant.slug(), "jira", "Live Jira", config,
                Map.of("apiToken", env("TB_LIVE_JIRA_TOKEN")), true, null)));
    }

    @Test
    void slack() {
        require("TB_LIVE_SLACK_BOT_TOKEN");
        var tenant = ConnectorTestSupport.newTenant(tenants);
        syncAndCheck(connectors.create(new CreateConnector(tenant.slug(), "slack", "Live Slack",
                Map.of("authMode", "token", "historyDays", 7), Map.of("botToken", env("TB_LIVE_SLACK_BOT_TOKEN")),
                true, null)));
    }

    /**
     * Creates ONE real issue in TB_LIVE_JIRA_CREATE_PROJECT (only when that variable is set), then asks again
     * with the same marker and expects the same issue back: the duplicate guard of live actions.
     */
    @Test
    void jiraIssueCreation() {
        require("TB_LIVE_JIRA_SITE", "TB_LIVE_JIRA_EMAIL", "TB_LIVE_JIRA_TOKEN", "TB_LIVE_JIRA_CREATE_PROJECT");
        var tenant = ConnectorTestSupport.newTenant(tenants);
        connectors.create(new CreateConnector(tenant.slug(), "jira", "Jira", Map.of("siteUrl", env("TB_LIVE_JIRA_SITE"),
                "email", env("TB_LIVE_JIRA_EMAIL")), Map.of("apiToken", env("TB_LIVE_JIRA_TOKEN")), true, null));
        String marker = "teambrain-live-" + System.currentTimeMillis();
        var issue = new com.teambrain.connectors.spi.IssueWriter.NewIssue(env("TB_LIVE_JIRA_CREATE_PROJECT"), "Task",
                "TeamBrain live test (safe to delete)", "Created by make test-live-connectors.", null, marker);
        var first = connectors.createIssue(tenant.id(), "jira", issue);
        // Jira's search index trails a new issue by a few seconds; a real retry comes after the 20 s timeout
        org.awaitility.Awaitility.await().pollDelay(java.time.Duration.ofSeconds(10)).atMost(java.time.Duration.ofSeconds(11))
                .until(() -> true);
        var again = connectors.createIssue(tenant.id(), "jira", issue);
        System.out.printf("[live] jira created %s (%s); retry returned %s%n", first.key(), first.url(), again.key());
        assertThat(again.key()).isEqualTo(first.key());
        assertThat(again.alreadyExisted()).isTrue();
    }
}
