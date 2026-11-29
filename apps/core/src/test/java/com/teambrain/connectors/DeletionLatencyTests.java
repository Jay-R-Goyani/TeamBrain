package com.teambrain.connectors;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.fakes.ConnectorFixtures;
import com.teambrain.connectors.fakes.FakeDrive;
import com.teambrain.connectors.fakes.FakeSlack;
import com.teambrain.connectors.fakes.FakeSources;
import com.teambrain.identity.Tenants;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Measures how long a source deletion takes to become a tombstone, for the two paths we have:
 * a webhook (pushes a hint and starts a sync right away), and polling (one incremental sync,
 * which the scheduler runs every interval). Numbers are printed for docs/project-progress.md.
 */
@IntegrationTest
@Import({ConnectorTestSupport.class, FakeSources.class})
class DeletionLatencyTests {

    @Autowired
    ConnectorService connectors;

    @Autowired
    Webhooks webhooks;

    @Autowired
    Tenants tenants;

    @Autowired
    JdbcClient jdbc;

    boolean deleted(String tenantSlug, String source, String id) {
        return Boolean.TRUE.equals(jdbc.sql("""
                SELECT deleted_at IS NOT NULL FROM document d JOIN tenant t ON t.id = d.tenant_id
                WHERE t.slug = ? AND d.source = ? AND d.external_id = ?""").params(tenantSlug, source, id)
                .query(Boolean.class).optional().orElse(false));
    }

    @Test
    void webhookDeletionLatency() {
        FakeSources.API.reset();
        var slack = new FakeSlack();
        slack.install(FakeSources.API);
        slack.user("U1", "a@kayzen.test");
        String ts = (Instant.now().getEpochSecond() - 60) + ".000100";
        slack.channel("C1", "general", false, "U1").messages.add(FakeSlack.message(ts, "U1", "to be deleted"));
        var tenant = ConnectorTestSupport.newTenant(tenants);
        var c = connectors.create(new CreateConnector(tenant.slug(), "slack", "Slack", Map.of("authMode", "token"),
                Map.of("botToken", slack.token, "signingSecret", "s"), true, null));
        connectors.syncNow(c.id());

        slack.channels.get("C1").messages.clear();
        String body = "{\"type\":\"event_callback\",\"event_id\":\"Ev9\",\"event\":{\"type\":\"message\","
                + "\"subtype\":\"message_deleted\",\"channel\":\"C1\",\"deleted_ts\":\"" + ts + "\"}}";
        String now = String.valueOf(Instant.now().getEpochSecond());
        var headers = new HashMap<String, String>();
        headers.put("x-slack-request-timestamp", now);
        headers.put("x-slack-signature", "v0=" + Webhooks.hmac("s", "v0:" + now + ":" + body));

        long start = System.nanoTime();
        webhooks.receive(c.id(), headers, body.getBytes(StandardCharsets.UTF_8));
        Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20))
                .until(() -> deleted(tenant.slug(), "slack", "C1/" + ts));
        long ms = Duration.ofNanos(System.nanoTime() - start).toMillis();
        System.out.println("[latency] webhook -> tombstone: " + ms + " ms");
        assertThat(ms).isLessThan(Duration.ofMinutes(5).toMillis());
    }

    @Test
    void pollingDeletionSyncDuration() {
        FakeSources.API.reset();
        var drive = new FakeDrive();
        drive.install(FakeSources.API);
        for (int i = 0; i < 50; i++) {
            drive.file("f" + i, "File " + i).permissions.add(FakeDrive.user("u1", "a@kayzen.test"));
        }
        var tenant = ConnectorTestSupport.newTenant(tenants);
        var c = connectors.create(new CreateConnector(tenant.slug(), "gdrive", "Drive",
                Map.of("clientId", "cid", "pageSize", 25), Map.of("clientSecret", "x"), true, null));
        String url = connectors.authorizationUrl(c.id());
        connectors.completeAuthorization(ConnectorFixtures.state(url), "good-code");
        connectors.syncNow(c.id());

        drive.removed("f7");
        long start = System.nanoTime();
        var result = connectors.syncNow(c.id());
        long ms = Duration.ofNanos(System.nanoTime() - start).toMillis();
        System.out.println("[latency] incremental sync that applies a Drive deletion: " + ms + " ms");
        assertThat(result.stats().deleted()).isEqualTo(1);
        assertThat(deleted(tenant.slug(), "gdrive", "f7")).isTrue();
    }
}
