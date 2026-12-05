package com.teambrain.connectors;

import static com.teambrain.connectors.fakes.FakeJira.holder;
import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.fakes.FakeJira;
import com.teambrain.connectors.fakes.FakeSources;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Two connectors of one type in a workspace (two Jira sites). Issue ids repeat across sites, so each
 * connector has its own source key: documents, principals and sweeps never mix. Here both point at the
 * same fake site, the worst case: every id collides.
 */
@IntegrationTest
@Import({ConnectorTestSupport.class, FakeSources.class})
class MultipleConnectorsTests {

    @Autowired
    ConnectorService connectors;
    @Autowired
    Tenants tenants;
    @Autowired
    JdbcClient jdbc;

    Tenant tenant;
    FakeJira jira;

    @BeforeEach
    void setUp() {
        FakeSources.API.reset();
        jira = new FakeJira();
        jira.install(FakeSources.API);
        tenant = ConnectorTestSupport.newTenant(tenants);
        jira.browseHolders.put("ENG", List.of(holder("group", "g-dev")));
        jira.groups.put("g-dev", List.of("u-a"));
        jira.issue("1001", "ENG-1", "ENG", "Login broken");
        jira.issue("1002", "ENG-2", "ENG", "Payment slow");
    }

    ConnectorView jira(String name) {
        return connectors.create(new CreateConnector(tenant.slug(), "jira", name, Map.of("siteUrl",
                FakeSources.API.base() + FakeJira.PREFIX, "email", jira.email), Map.of("apiToken", jira.token), true, null));
    }

    List<String> sources(String externalId) {
        return jdbc.sql("SELECT source FROM document WHERE tenant_id = ? AND external_id = ? AND deleted_at IS NULL "
                + "ORDER BY source").params(tenant.id(), externalId).query(String.class).list();
    }

    @Test
    void eachConnectorKeepsItsOwnDocumentsPrincipalsAndSweeps() {
        var first = jira("Jira");
        var second = jira("Jira EU");
        assertThat(connectors.syncNow(first.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(connectors.syncNow(second.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);

        // the same issue id from two sites is two documents
        assertThat(sources("1001")).containsExactly("jira", "jira.eu");
        String acl = jdbc.sql("SELECT acl::text FROM document WHERE tenant_id = ? AND source = 'jira.eu' AND external_id = '1001'")
                .param(tenant.id()).query(String.class).single();
        assertThat(acl).contains("s:" + tenant.slug() + ":jira.eu:g-dev").doesNotContain(":jira:g-dev");

        // a reconcile of one site sweeps only its own documents
        jira.issues.remove("1002");
        assertThat(connectors.syncNow(second.id(), true).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(sources("1002")).containsExactly("jira");

        // disconnecting one removes only its documents
        connectors.delete(second.id());
        assertThat(sources("1001")).containsExactly("jira");
    }

    @Test
    void sourceKeysAreTheTypeFirstThenNamedAndUnique() {
        assertThat(ConnectorService.sourceKey(Set.of(), "jira", "Anything")).isEqualTo("jira");
        assertThat(ConnectorService.sourceKey(Set.of("jira"), "jira", "Jira EU")).isEqualTo("jira.eu");
        assertThat(ConnectorService.sourceKey(Set.of("jira", "jira.eu"), "jira", "Jira EU")).isEqualTo("jira.eu-2");
        assertThat(ConnectorService.sourceKey(Set.of("slack"), "slack", "Slack")).isEqualTo("slack.2");
        assertThat(ConnectorService.sourceKey(Set.of("slack"), "slack", "Ünïcode Workspace!!")).isEqualTo("slack.unicode-workspace");
    }
}
