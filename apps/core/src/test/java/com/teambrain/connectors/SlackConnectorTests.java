package com.teambrain.connectors;

import static com.teambrain.connectors.fakes.ConnectorFixtures.doc;
import static com.teambrain.connectors.fakes.ConnectorFixtures.live;
import static com.teambrain.connectors.fakes.FakeSlack.message;
import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.fakes.ConnectorFixtures;
import com.teambrain.connectors.fakes.FakeSlack;
import com.teambrain.connectors.fakes.FakeSources;
import com.teambrain.documents.internal.ObjectStore;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
@Import({ConnectorTestSupport.class, FakeSources.class})
class SlackConnectorTests {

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

    FakeSlack slack;
    Tenant tenant;
    ConnectorView connector;

    @BeforeEach
    void setUp() {
        FakeSources.API.reset();
        slack = new FakeSlack();
        slack.install(FakeSources.API);
        tenant = ConnectorTestSupport.newTenant(tenants);
        connector = create(false);

        slack.user("U1", "ana@kayzen.test");
        slack.user("U2", "raj@kayzen.test");
        slack.user("U3", "guest@partner.test").guest = true;
        slack.user("UB", null).bot = true;
        slack.user("UX", "gone@kayzen.test").deleted = true;

        long base = Instant.now().minus(Duration.ofDays(1)).getEpochSecond();
        var general = slack.channel("C1", "general", false, "U1", "U2", "U3");
        var thread = message(base + ".000100", "U1", "Deploy at 5?");
        thread.replies.add(message(base + ".000200", "U2", "Yes, after QA"));
        general.messages.add(thread);
        general.messages.add(message(base + ".000300", "U2", "Lunch?"));
        var priv = slack.channel("G1", "exec", true, "U1");
        priv.messages.add(message(base + ".000400", "U1", "Board numbers"));
        var notJoined = slack.channel("C9", "random", false, "U1", "U2");
        notJoined.botIsMember = false;
        notJoined.messages.add(message(base + ".000500", "U2", "cat pics"));
    }

    ConnectorView create(boolean includePrivate) {
        return connectors.create(new CreateConnector(tenant.slug(), "slack", "Slack",
                Map.of("authMode", "token", "includePrivateChannels", includePrivate, "pageSize", 1),
                Map.of("botToken", "xoxb-test-token", "signingSecret", "slack-signing"), true, null));
    }

    Map<String, Object> row(String id) {
        return doc(jdbc, tenant.id(), "slack", id);
    }

    long liveIn(String channel) {
        return jdbc.sql("""
                SELECT count(*) FROM document WHERE tenant_id = ? AND source = 'slack' AND external_id LIKE ?
                  AND deleted_at IS NULL""").params(tenant.id(), channel + "/%").query(Long.class).single();
    }

    String t() {
        return tenant.slug();
    }

    String threadId() {
        return "C1/" + slack.channels.get("C1").messages.getFirst().ts;
    }

    @Test
    void publicChannelsOnlyByDefaultWithThreadsAndChannelAcls() {
        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        // C1's two threads and C9's (public: joined); G1 is private and private channels are off
        assertThat(live(jdbc, tenant.id(), "slack")).isEqualTo(3);
        // documents name only their channel; a public channel's group contains the workspace group
        assertThat(row(threadId()).get("acl")).isEqualTo("[\"s:" + t() + ":slack:C1\"]");
        String content = new String(objects.get((String) row(threadId()).get("object_key")), StandardCharsets.UTF_8);
        assertThat(content).contains("Deploy at 5?").contains("Yes, after QA");
        assertThat((String) row(threadId()).get("url")).startsWith("https://kayzen-test.slack.com/archives/C1/p");
    }

    @Test
    void removingAndReconnectingTheSourceBringsUnchangedThreadsBack() {
        connectors.syncNow(connector.id());
        long before = live(jdbc, tenant.id(), "slack");
        assertThat(before).isPositive();

        // removal tombstones everything without a source version...
        connectors.delete(connector.id());
        assertThat(live(jdbc, tenant.id(), "slack")).isZero();

        // ...so the same, unchanged threads come back when the source is connected again
        connector = create(false);
        var result = connectors.syncNow(connector.id());
        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().updated()).isEqualTo((int) before);
        assertThat(live(jdbc, tenant.id(), "slack")).isEqualTo(before);
        assertThat(row(threadId()).get("acl")).isEqualTo("[\"s:" + t() + ":slack:C1\"]");
    }

    @Test
    void privateChannelsNeedOptInAndAreNeverWorkspaceWide() {
        connectors.delete(connector.id());
        var withPrivate = create(true);
        connectors.syncNow(withPrivate.id());
        String id = "G1/" + slack.channels.get("G1").messages.getFirst().ts;
        assertThat(row(id).get("acl")).isEqualTo("[\"s:" + t() + ":slack:G1\"]");
        assertThat(withPrivate.requiredScopes()).contains("groups:history");
    }

    @Test
    void workspaceGroupExcludesGuestsBotsAndDeactivatedUsers() {
        connectors.syncNow(connector.id());
        var workspace = jdbc.sql("""
                SELECT member_source_id FROM source_membership WHERE tenant_id = ? AND source = 'slack'
                  AND group_source_id = 'workspace' ORDER BY 1""").param(tenant.id()).query(String.class).list();
        assertThat(workspace).containsExactly("U1", "U2");
        var channel = jdbc.sql("""
                SELECT member_source_id FROM source_membership WHERE tenant_id = ? AND source = 'slack'
                  AND group_source_id = 'C1' ORDER BY 1""").param(tenant.id()).query(String.class).list();
        assertThat(channel).containsExactly("U1", "U2", "U3", "workspace");
        String status = jdbc.sql("SELECT status FROM source_identity WHERE tenant_id = ? AND source = 'slack' AND source_id = 'UX'")
                .param(tenant.id()).query(String.class).single();
        assertThat(status).isEqualTo("inactive");
    }

    @Test
    void membershipChangesAndDeactivationPropagate() {
        connectors.syncNow(connector.id());
        slack.channels.get("C1").members.remove("U2");
        slack.users.get("U1").deleted = true;
        connectors.syncNow(connector.id());
        var channel = jdbc.sql("""
                SELECT member_source_id FROM source_membership WHERE tenant_id = ? AND source = 'slack'
                  AND group_source_id = 'C1' ORDER BY 1""").param(tenant.id()).query(String.class).list();
        assertThat(channel).containsExactly("U1", "U3", "workspace");
        String status = jdbc.sql("SELECT status FROM source_identity WHERE tenant_id = ? AND source = 'slack' AND source_id = 'U1'")
                .param(tenant.id()).query(String.class).single();
        assertThat(status).isEqualTo("inactive");
    }

    @Test
    void secondSyncIsANoOpThenEditsAndRepliesUpdate() {
        connectors.syncNow(connector.id());
        assertThat(connectors.syncNow(connector.id()).stats().changed()).isZero();

        var root = slack.channels.get("C1").messages.getFirst();
        String later = Instant.now().getEpochSecond() + ".000900";
        root.replies.add(message(later, "U1", "Shipped"));
        var lunch = slack.channels.get("C1").messages.get(1);
        lunch.text = "Lunch at 1?";
        lunch.editedTs = Instant.now().getEpochSecond() + ".000901";

        var result = connectors.syncNow(connector.id());
        assertThat(result.stats().updated()).isEqualTo(2);
    }

    @Test
    void signedDeletionWebhookRemovesTheThread() {
        connectors.syncNow(connector.id());
        var root = slack.channels.get("C1").messages.removeFirst();
        String body = "{\"type\":\"event_callback\",\"event_id\":\"Ev1\",\"event\":{\"type\":\"message\","
                + "\"subtype\":\"message_deleted\",\"channel\":\"C1\",\"deleted_ts\":\"" + root.ts + "\"}}";
        assertThat(slackWebhook(body, Instant.now()).status()).isEqualTo(200);
        Awaitility.await().atMost(Duration.ofSeconds(10))
                .until(() -> Boolean.TRUE.equals(row("C1/" + root.ts).get("deleted")));
    }

    @Test
    void webhookVerificationRejectsForgeriesAndReplays() {
        String body = "{\"type\":\"event_callback\",\"event_id\":\"Ev2\",\"event\":{\"type\":\"message\",\"channel\":\"C1\"}}";
        var headers = new HashMap<String, String>();
        headers.put("x-slack-request-timestamp", String.valueOf(Instant.now().getEpochSecond()));
        headers.put("x-slack-signature", "v0=deadbeef");
        assertThat(webhooks.receive(connector.id(), headers, bytes(body)).status()).isEqualTo(401);
        // correctly signed, but 10 minutes old
        assertThat(slackWebhook(body, Instant.now().minus(Duration.ofMinutes(10))).status()).isEqualTo(401);
        String challenge = "{\"type\":\"url_verification\",\"challenge\":\"abc123\"}";
        assertThat(slackWebhook(challenge, Instant.now()).body()).isEqualTo("abc123");
    }

    @Test
    void publicChannelsAreJoinedOnlyWhenAllowedAndNeverAgainAfterTheAppIsRemoved() {
        connectors.delete(connector.id());
        var invitedOnly = connectors.create(new CreateConnector(tenant.slug(), "slack", "Slack invited only",
                Map.of("authMode", "token", "joinPublicChannels", false),
                Map.of("botToken", "xoxb-test-token", "signingSecret", "slack-signing"), true, null));
        connectors.syncNow(invitedOnly.id());
        assertThat(slack.channels.get("C9").botIsMember).isFalse();
        connectors.delete(invitedOnly.id());

        connector = create(false);
        connectors.syncNow(connector.id());
        assertThat(slack.channels.get("C9").botIsMember).isTrue();
        assertThat(slack.channels.get("G1").botIsMember).isTrue(); // invited; private channels are never joined
        // removed from C9 by someone in the workspace: the next run drops it and doesn't join it again
        slack.channels.get("C9").botIsMember = false;
        connectors.syncNow(connector.id());
        assertThat(slack.channels.get("C9").botIsMember).isFalse();
        assertThat(liveIn("C9")).isZero();
    }

    @Test
    void anAppInNoChannelThatCantJoinAsksToBeReconnectedInsteadOfSyncingNothing() {
        slack.canJoin = false;
        slack.channels.values().forEach(c -> c.botIsMember = false);
        var result = connectors.syncNow(connector.id());
        assertThat(result.status()).isEqualTo(SyncResult.Status.FAILED);
        assertThat(result.error()).contains("channels:join");
        assertThat(connectors.get(connector.id()).authState()).isEqualTo("reauthorization_required");

        // with the scope missing but a channel it was invited to, it reads that channel
        slack.channels.get("C1").botIsMember = true;
        assertThat(connectors.syncNow(connector.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
    }

    @Test
    void channelTheBotLeftIsDropped() {
        connectors.syncNow(connector.id());
        slack.channels.get("C1").botIsMember = false;
        var result = connectors.syncNow(connector.id());
        assertThat(result.stats().deleted()).isEqualTo(2);
        assertThat(liveIn("C1")).isZero();
        assertThat(slack.channels.get("C1").botIsMember).isFalse(); // and not joined again
    }

    @Test
    void reconcileDeletesMessagesThatVanishedSilently() {
        connectors.syncNow(connector.id());
        slack.channels.get("C1").messages.remove(1);
        assertThat(connectors.syncNow(connector.id()).stats().deleted()).isZero();
        var reconcile = connectors.syncNow(connector.id(), true);
        assertThat(reconcile.stats().deleted()).isEqualTo(1);
        assertThat(live(jdbc, tenant.id(), "slack")).isEqualTo(2); // C1's remaining thread and C9's
    }

    @Test
    void rateLimitsAreRetried() {
        slack.rateLimitNext.set(2);
        var result = connectors.syncNow(connector.id());
        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().rateLimited()).isEqualTo(2);
    }

    @Test
    void oauthInstallStoresTheBotTokenAndTeam() {
        connectors.delete(connector.id());
        var oauth = connectors.create(new CreateConnector(tenant.slug(), "slack", "Slack OAuth",
                Map.of("clientId", "cid"), Map.of("clientSecret", "slack-client-secret"), true, null));
        String url = connectors.authorizationUrl(oauth.id());
        assertThat(url).contains("scope=channels%3Aread%2Cchannels%3Ahistory");
        var done = connectors.completeAuthorization(ConnectorFixtures.state(url), "good-code");
        assertThat(done.authState()).isEqualTo("authorized");
        assertThat(done.config()).containsEntry("teamId", "T1");
        assertThat(connectors.syncNow(oauth.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
    }

    Webhooks.Reply slackWebhook(String body, Instant at) {
        String ts = String.valueOf(at.getEpochSecond());
        var headers = new HashMap<String, String>();
        headers.put("x-slack-request-timestamp", ts);
        headers.put("x-slack-signature", "v0=" + Webhooks.hmac("slack-signing", "v0:" + ts + ":" + body));
        return webhooks.receive(connector.id(), headers, bytes(body));
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
