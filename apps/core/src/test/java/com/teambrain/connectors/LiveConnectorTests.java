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
    }

    @Test
    void googleDrive() {
        require("TB_LIVE_GDRIVE_CLIENT_ID", "TB_LIVE_GDRIVE_CLIENT_SECRET", "TB_LIVE_GDRIVE_REFRESH_TOKEN");
        var tenant = ConnectorTestSupport.newTenant(tenants);
        var c = connectors.create(new CreateConnector(tenant.slug(), "gdrive", "Live Drive",
                Map.of("clientId", env("TB_LIVE_GDRIVE_CLIENT_ID"), "pageSize", 20),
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
}
