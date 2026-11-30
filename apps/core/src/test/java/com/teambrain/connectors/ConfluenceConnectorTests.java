package com.teambrain.connectors;

import static com.teambrain.connectors.fakes.ConnectorFixtures.doc;
import static com.teambrain.connectors.fakes.ConnectorFixtures.live;
import static com.teambrain.connectors.fakes.FakeConfluence.read;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport.EventLog;
import com.teambrain.connectors.atlassian.AtlassianSites;
import com.teambrain.connectors.fakes.FakeConfluence;
import com.teambrain.connectors.fakes.FakeSources;
import com.teambrain.documents.DocumentChanged.ChangeType;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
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

@IntegrationTest
@Import({ConnectorTestSupport.class, FakeSources.class})
class ConfluenceConnectorTests {

    @Autowired
    ConnectorService connectors;

    @Autowired
    Webhooks webhooks;

    @Autowired
    Tenants tenants;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventLog events;

    FakeConfluence conf;
    Tenant tenant;
    ConnectorView connector;

    @BeforeEach
    void setUp() {
        FakeSources.API.reset();
        conf = new FakeConfluence();
        conf.install(FakeSources.API);
        tenant = ConnectorTestSupport.newTenant(tenants);
        connector = connectors.create(new CreateConnector(tenant.slug(), "confluence", "Wiki",
                Map.of("siteUrl", FakeSources.API.base() + FakeConfluence.PREFIX, "email", conf.email, "pageSize", 2),
                Map.of("apiToken", conf.token, "webhookSecret", "hook-secret"), true, null));

        conf.spaces.put("s1", "ENG");
        conf.spacePermissions.put("s1", List.of(read("group", "g-eng"), read("user", "u-pm")));
        conf.groups.put("g-eng", List.of("u-ann", "u-bo", "u-cy"));
        conf.groups.put("g-leads", List.of("u-ann", "u-zed"));
        conf.page("p1", "s1", null, "Architecture");
        var secret = conf.page("p2", "s1", "p1", "Restricted parent");
        secret.restrictedGroups.add("g-leads");
        conf.page("p3", "s1", "p2", "Child of restricted");
    }

    Map<String, Object> row(String id) {
        return doc(jdbc, tenant.id(), "confluence", id);
    }

    String t() {
        return tenant.slug();
    }

    @Test
    void spaceAccessAndInheritedRestrictionsAreIntersected() {
        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(live(jdbc, tenant.id(), "confluence")).isEqualTo(3);
        // open page: space principals, groups kept as groups
        assertThat(row("p1").get("acl")).isEqualTo("[\"i:" + t() + ":confluence:u-pm\", \"s:" + t() + ":confluence:g-eng\"]");
        // restricted to g-leads: only people in both the space (g-eng or u-pm) and g-leads
        assertThat(row("p2").get("acl")).isEqualTo("[\"i:" + t() + ":confluence:u-ann\"]");
        // the child inherits its parent's restriction
        assertThat(row("p3").get("acl")).isEqualTo("[\"i:" + t() + ":confluence:u-ann\"]");
        assertThat((String) row("p3").get("metadata")).contains("\"parentId\": \"p2\"").contains("\"ancestors\": [\"p1\", \"p2\"]");
        assertThat((String) row("p1").get("url")).endsWith("/wiki/spaces/ENG/pages/p1");
    }

    @Test
    void unreadableRestrictionsQuarantineThePage() {
        conf.pages.get("p3").restrictionsForbidden = true;
        connectors.syncNow(connector.id());
        assertThat(row("p3").get("permission_state")).isEqualTo("incomplete");
        assertThat(row("p3").get("acl")).isEqualTo("[]");
    }

    @Test
    void spaceRolesNarrowButNeverBroaden() {
        conf.spacePermissions.put("s1", List.of(read("role", "r-viewers")));
        connectors.syncNow(connector.id());
        assertThat(row("p1").get("acl")).isEqualTo("[\"s:" + t() + ":confluence:role:r-viewers\"]");
        assertThat(row("p2").get("acl")).isEqualTo("[]");
    }

    @Test
    void secondSyncIsANoOpAndEditsAreUpdates() {
        connectors.syncNow(connector.id());
        assertThat(connectors.syncNow(connector.id()).stats().changed()).isZero();

        var p1 = conf.pages.get("p1");
        p1.body = "<p>new <b>text</b> &amp; more</p>";
        p1.version = 2;
        p1.modified = Instant.parse("2026-01-02T10:00:00Z");

        var result = connectors.syncNow(connector.id());
        assertThat(result.stats().updated()).isEqualTo(1);
        assertThat(result.stats().changed()).isEqualTo(1);
    }

    @Test
    void restrictionChangeArrivesByWebhookWithoutAVersionBump() {
        // an old page: outside the incremental query's look-back window
        conf.pages.get("p3").modified = Instant.parse("2025-06-01T10:00:00Z");
        connectors.syncNow(connector.id());
        conf.pages.get("p3").restrictedUsers.add("u-ann");
        conf.pages.get("p3").restrictedGroups.clear();
        conf.pages.get("p2").restrictedGroups.clear();
        conf.pages.get("p2").version = 2;
        conf.pages.get("p3").restrictedUsers.clear();
        conf.pages.get("p3").restrictedUsers.add("u-bo");

        // the incremental run re-reads p2 (recently edited) but can't know p3's restriction changed
        connectors.syncNow(connector.id());
        assertThat(row("p3").get("acl")).isEqualTo("[\"i:" + t() + ":confluence:u-ann\"]");

        assertThat(webhook("{\"eventType\":\"content_permissions_updated\",\"page\":{\"id\":\"p3\"}}", "evt-1")
                .status()).isEqualTo(200);
        awaitWebhooksHandled();

        assertThat(row("p3").get("acl")).isEqualTo("[\"i:" + t() + ":confluence:u-bo\"]");
        assertThat(events.forTenant(tenant.id())).anyMatch(e -> e.externalId().equals("p3")
                && e.change() == ChangeType.PERMISSIONS);
    }

    @Test
    void reconcileAlsoCatchesRestrictionChangesAndDeletions() {
        connectors.syncNow(connector.id());
        conf.pages.get("p1").restrictedGroups.add("g-leads");
        conf.delete("p3");

        var result = connectors.syncNow(connector.id(), true);

        assertThat(result.stats().permissionsUpdated()).isGreaterThanOrEqualTo(1);
        assertThat(result.stats().deleted()).isEqualTo(1);
        assertThat(row("p3").get("deleted")).isEqualTo(true);
    }

    @Test
    void deletionWebhookRemovesThePage() {
        connectors.syncNow(connector.id());
        conf.delete("p1");
        webhook("{\"eventType\":\"page_removed\",\"page\":{\"id\":\"p1\"}}", "evt-del");
        awaitWebhooksHandled();
        assertThat(row("p1").get("deleted")).isEqualTo(true);
    }

    @Test
    void groupMembershipChangesReachIntersectedAcls() {
        connectors.syncNow(connector.id());
        conf.groups.put("g-leads", List.of("u-zed")); // u-ann leaves the leads group
        connectors.syncNow(connector.id(), true);
        assertThat(row("p2").get("acl")).isEqualTo("[]");
        long annInLeads = jdbc.sql("""
                SELECT count(*) FROM source_membership WHERE tenant_id = ? AND source = 'confluence'
                  AND group_source_id = 'g-leads' AND member_source_id = 'u-ann'""").param(tenant.id())
                .query(Long.class).single();
        assertThat(annInLeads).isZero();
    }

    @Test
    void webhooksMustBeSignedAndAreDeduplicated() {
        String body = "{\"eventType\":\"page_updated\",\"page\":{\"id\":\"p1\"}}";
        assertThat(webhooks.receive(connector.id(), Map.of("x-hub-signature", "sha256=00"), bytes(body)).status())
                .isEqualTo(401);
        assertThat(webhooks.receive(connector.id(), Map.of(), bytes(body)).status()).isEqualTo(401);
        assertThat(webhook(body, "same-id").body()).isEqualTo("ok");
        assertThat(webhook(body, "same-id").body()).isEqualTo("duplicate");
        // an unknown connector looks exactly like a bad signature: nothing to learn about what exists
        var unknown = webhooks.receive(UUID.randomUUID(), Map.of(), bytes(body));
        var unsigned = webhooks.receive(connector.id(), Map.of(), bytes(body));
        assertThat(unknown).isEqualTo(unsigned);
        assertThat(unknown.status()).isEqualTo(401);
    }

    @Test
    void siteUrlMustBeAnAtlassianCloudSite() {
        for (String site : List.of("http://169.254.169.254/latest", "https://intranet.example.com",
                "https://kayzen.atlassian.net.evil.test", "https://evil.test/.atlassian.net", "http://kayzen.atlassian.net",
                "https://user@kayzen.atlassian.net", "https://kayzen.atlassian.net:8443", "http://localhost.evil.test")) {
            assertThatThrownBy(() -> connectors.update(connector.id(), new UpdateConnector(null,
                    Map.of("siteUrl", site, "email", conf.email), null, null, null, false, false)))
                    .as(site).isInstanceOf(ConnectorErrors.Invalid.class).hasMessageContaining("siteUrl");
        }
        var sites = new AtlassianSites(List.of(".atlassian.net"), false);
        assertThat(sites.check("https://kayzen.atlassian.net").getHost()).isEqualTo("kayzen.atlassian.net");
        assertThat(sites.check("https://kayzen.atlassian.net/wiki/").getHost()).isEqualTo("kayzen.atlassian.net");
        // local test doubles only when this server's Atlassian endpoints are local themselves
        assertThatThrownBy(() -> sites.check("http://127.0.0.1:8080")).isInstanceOf(IllegalArgumentException.class);
        assertThat(new AtlassianSites(List.of(".atlassian.net"), true)
                .check("http://127.0.0.1:8080/confluence").getPort()).isEqualTo(8080);
    }

    @Test
    void aStoredSiteOutsideTheAllowListIsNotCalled() {
        // e.g. written before the check existed
        jdbc.sql("UPDATE connector SET config = config || '{\"siteUrl\": \"https://intranet.example.com\"}'::jsonb "
                + "WHERE id = ?").param(connector.id()).update();
        var result = connectors.syncNow(connector.id());
        assertThat(result.status()).isEqualTo(SyncResult.Status.FAILED);
        assertThat(result.error()).contains("siteUrl");
    }

    @Test
    void connectionTestUsesTheApiToken() {
        assertThat(connectors.testConnection(connector.id()).ok()).isTrue();
        connectors.putSecrets(connector.id(), Map.of("apiToken", "wrong-token-value"));
        var failed = connectors.testConnection(connector.id());
        assertThat(failed.ok()).isFalse();
        assertThat(failed.detail()).doesNotContain("wrong-token-value");
    }

    Webhooks.Reply webhook(String body, String id) {
        var headers = new HashMap<String, String>();
        headers.put("x-hub-signature", "sha256=" + Webhooks.hmac("hook-secret", bytes(body)));
        headers.put("x-atlassian-webhook-identifier", id);
        return webhooks.receive(connector.id(), headers, bytes(body));
    }

    // a webhook starts a sync in the background; wait until it has handled every event
    void awaitWebhooksHandled() {
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql(
                "SELECT count(*) FROM webhook_event WHERE connector_id = ? AND processed_at IS NULL")
                .param(connector.id()).query(Long.class).single() == 0
                && !"running".equals(connectors.get(connector.id()).sync().status()));
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
