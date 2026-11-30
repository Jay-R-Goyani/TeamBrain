package com.teambrain.connectors;

import static com.teambrain.connectors.ConnectorTestSupport.doc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport.EventLog;
import com.teambrain.connectors.spi.ConnectorException;
import com.teambrain.connectors.spi.DeletedDocument;
import com.teambrain.connectors.spi.SourceDocument;
import com.teambrain.connectors.spi.SyncCursor;
import com.teambrain.connectors.spi.SyncPage;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.permissions.Acl;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@Import(ConnectorTestSupport.class)
@TestPropertySource(properties = {"teambrain.connectors.retry-backoff=PT0.01S", "teambrain.connectors.page-retries=2"})
class SyncEngineTests {

    @Autowired
    ConnectorService connectors;

    @Autowired
    FakeConnectorFactory fake;

    @Autowired
    Tenants tenants;

    @Autowired
    EventLog events;

    @Autowired
    JdbcClient jdbc;

    Tenant tenant;
    ConnectorView connector;
    FakeConnectorFactory.Script script;

    @BeforeEach
    void setUp() {
        tenant = ConnectorTestSupport.newTenant(tenants);
        connector = connectors.create(new CreateConnector(tenant.slug(), "fake", "fake-source", Map.of(),
                Map.of("apiToken", "s3cr3t-token-value"), true, null));
        script = fake.script(connector.id());
    }

    SyncPage page(SyncPage p) {
        return p;
    }

    void pages(SyncPage... pages) {
        script.pages.clear();
        script.pages.addAll(List.of(pages));
    }

    SyncPage docs(Object... idVersionText) {
        var list = new ArrayList<SourceDocument>();
        for (int i = 0; i < idVersionText.length; i += 3) {
            list.add(doc(tenant.slug(), (String) idVersionText[i], (Long) idVersionText[i + 1],
                    (String) idVersionText[i + 2]));
        }
        return new SyncPage(list, List.of(), SyncCursor.START, true);
    }

    long liveDocuments() {
        return jdbc.sql("SELECT count(*) FROM document WHERE tenant_id = ? AND deleted_at IS NULL")
                .param(tenant.id()).query(Long.class).single();
    }

    String savedCursor() {
        return jdbc.sql("SELECT cursor FROM sync_cursor WHERE connector_id = ?").param(connector.id())
                .query(String.class).single();
    }

    @Test
    void processesAllPagesAndSavesTheCursor() {
        pages(docs("a", 1L, "A", "b", 1L, "B"), docs("c", 1L, "C"));

        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().pages()).isEqualTo(2);
        assertThat(result.stats().created()).isEqualTo(3);
        assertThat(liveDocuments()).isEqualTo(3);
        assertThat(savedCursor()).isEqualTo("2");
        var status = connectors.get(connector.id()).sync();
        assertThat(status.status()).isEqualTo("succeeded");
        assertThat(status.lastSuccessAt()).isNotNull();
        assertThat(status.lastRun()).containsEntry("created", 3);
    }

    @Test
    void secondRunWithNothingNewChangesNothing() {
        pages(docs("a", 1L, "A"));
        connectors.syncNow(connector.id());
        int eventsAfterFirst = events.forTenant(tenant.id()).size();

        // resume from the saved cursor: nothing new
        var second = connectors.syncNow(connector.id());
        assertThat(second.stats().changed()).isZero();

        // replay everything from the start (e.g. cursor lost): still no changes, no events
        jdbc.sql("UPDATE sync_cursor SET cursor = NULL WHERE connector_id = ?").param(connector.id()).update();
        var replay = connectors.syncNow(connector.id());
        assertThat(replay.stats().changed()).isZero();
        assertThat(replay.stats().stale()).isEqualTo(1);
        assertThat(events.forTenant(tenant.id())).hasSize(eventsAfterFirst);
    }

    @Test
    void handlesUpdatesDeletesAndOutOfOrderVersions() {
        pages(docs("a", 1L, "A", "b", 1L, "B"));
        connectors.syncNow(connector.id());

        pages(docs("a", 1L, "A", "b", 1L, "B"),
                new SyncPage(List.of(doc(tenant.slug(), "a", 3L, "A v3"), doc(tenant.slug(), "a", 2L, "A v2 late")),
                        List.of(new DeletedDocument("b", 2)), SyncCursor.START, false));
        var result = connectors.syncNow(connector.id());

        assertThat(result.stats().updated()).isEqualTo(1);
        assertThat(result.stats().stale()).isEqualTo(1);
        assertThat(result.stats().deleted()).isEqualTo(1);
        assertThat(liveDocuments()).isEqualTo(1);
        assertThat(events.forTenant(tenant.id())).extracting(e -> e.externalId() + ":" + e.change())
                .containsExactly("a:CREATED", "b:CREATED", "a:UPDATED", "b:DELETED");
        assertThat(events.forTenant(tenant.id())).allSatisfy(e -> {
            assertThat(e.connectorId()).isEqualTo(connector.id());
            assertThat(e.source()).isEqualTo("fake");
        });
    }

    @Test
    void retryableFailuresAreRetried() {
        pages(docs("a", 1L, "A"));
        script.failures.add(new ConnectorException("429 rate limited", true));
        script.failures.add(new ConnectorException("timeout", true));

        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(script.cursorsSeen).hasSize(3);
    }

    @Test
    void nonRetryableFailureStopsAndNextRunResumesFromSavedCursor() {
        pages(docs("a", 1L, "A"), docs("b", 1L, "B"), docs("c", 1L, "C"));
        // first page succeeds, then a permanent failure
        script.pause = null;
        connectors.syncNow(connector.id()); // full run to create a, b, c
        jdbc.sql("UPDATE sync_cursor SET cursor = '1' WHERE connector_id = ?").param(connector.id()).update();
        script.failures.add(new ConnectorException("401 unauthorized for token s3cr3t-token-value", false));

        var failed = connectors.syncNow(connector.id());

        assertThat(failed.status()).isEqualTo(SyncResult.Status.FAILED);
        assertThat(failed.error()).contains("401").doesNotContain("s3cr3t-token-value").contains("****");
        var status = connectors.get(connector.id()).sync();
        assertThat(status.status()).isEqualTo("failed");
        assertThat(status.consecutiveFailures()).isEqualTo(1);
        assertThat(status.lastError()).doesNotContain("s3cr3t-token-value");
        assertThat(savedCursor()).isEqualTo("1");

        script.cursorsSeen.clear();
        var resumed = connectors.syncNow(connector.id());
        assertThat(resumed.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(script.cursorsSeen.getFirst()).isEqualTo("1");
        assertThat(connectors.get(connector.id()).sync().consecutiveFailures()).isZero();
    }

    @Test
    void retriesAreLimited() {
        pages(docs("a", 1L, "A"));
        for (int i = 0; i < 5; i++) {
            script.failures.add(new ConnectorException("503", true));
        }
        var result = connectors.syncNow(connector.id());
        assertThat(result.status()).isEqualTo(SyncResult.Status.FAILED);
        assertThat(script.cursorsSeen).hasSize(3); // first try + 2 retries
    }

    @Test
    void badDocumentIsRejectedWithoutFailingTheRun() {
        var foreign = new Acl(List.of("g:someone-else:hr"));
        pages(new SyncPage(List.of(doc("bad", 1, "x", foreign), doc(tenant.slug(), "good", 1, "y")), List.of(),
                SyncCursor.START, false));

        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().rejected()).isEqualTo(1);
        assertThat(result.stats().created()).isEqualTo(1);
    }

    @Test
    void connectorReceivesDecryptedSecret() {
        pages(docs("a", 1L, "A"));
        connectors.syncNow(connector.id());
        assertThat(script.secretsSeen).containsExactly("s3cr3t-token-value");
        byte[] stored = jdbc.sql("SELECT ciphertext FROM connector_secret WHERE connector_id = ?")
                .param(connector.id()).query(byte[].class).single();
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("s3cr3t");
        assertThat(connectors.get(connector.id()).secretNames()).containsExactly("apiToken");
    }

    @Test
    void onlyOneSyncPerConnectorAtATime() throws Exception {
        pages(docs("a", 1L, "A"));
        script.pause = new CountDownLatch(1);
        script.started = new CountDownLatch(1);
        connectors.startSync(connector.id());
        assertThat(script.started.await(10, TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(() -> connectors.syncNow(connector.id())).isInstanceOf(ConnectorErrors.Conflict.class);
        assertThatThrownBy(() -> connectors.startSync(connector.id())).isInstanceOf(ConnectorErrors.Conflict.class);

        script.pause.countDown();
        Awaitility.await().atMost(Duration.ofSeconds(10))
                .until(() -> "succeeded".equals(connectors.get(connector.id()).sync().status()));
        script.pause = null;
        assertThat(connectors.syncNow(connector.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
    }

    @Test
    void schedulerStartsDueConnectorsAndSkipsLockedOnes() {
        pages(docs("a", 1L, "A"));
        var other = connectors.create(new CreateConnector(ConnectorTestSupport.newTenant(tenants).slug(), "fake",
                "other", Map.of(), Map.of(), true, null));
        fake.script(other.id()).pages.add(docs("z", 1L, "Z"));

        // other tests' connectors may be due as well; the scheduler starts a few per tick
        assertThat(connectors.startDueSyncs()).isPositive();
        Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> {
            connectors.startDueSyncs();
            return "succeeded".equals(connectors.get(connector.id()).sync().status())
                    && "succeeded".equals(connectors.get(other.id()).sync().status());
        });
        // both just ran, so neither is due again (other tests' connectors may be, e.g. pending webhooks)
        var before = List.of(connectors.get(connector.id()).sync().lastAttemptAt(),
                connectors.get(other.id()).sync().lastAttemptAt());
        connectors.startDueSyncs();
        assertThat(List.of(connectors.get(connector.id()).sync().lastAttemptAt(),
                connectors.get(other.id()).sync().lastAttemptAt())).isEqualTo(before);
    }

    @Test
    void schedulerRunsAtMostTheConfiguredNumberOfSyncsAtOnce() {
        var hold = new CountDownLatch(1);
        var ids = new ArrayList<UUID>();
        for (int i = 0; i < 6; i++) {
            var c = connectors.create(new CreateConnector(ConnectorTestSupport.newTenant(tenants).slug(), "fake",
                    "held-" + i, Map.of(), Map.of(), true, null));
            fake.script(c.id()).pause = hold;
            ids.add(c.id());
        }
        try {
            // the limit covers every sync of this instance: let other tests' background syncs finish
            Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> connectors.runningSyncs() == 0);
            for (int tick = 0; tick < 3; tick++) {
                connectors.startDueSyncs();
            }
            assertThat(connectors.runningSyncs()).isBetween(1, 4);
            // other tests' never-synced connectors may come first; ours stay running (held) once started
            Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> {
                connectors.startDueSyncs();
                return ids.stream().filter(id -> "running".equals(connectors.get(id).sync().status())).count() == 4;
            });
            assertThat(connectors.runningSyncs()).isEqualTo(4);
            long running = ids.stream().filter(id -> "running".equals(connectors.get(id).sync().status())).count();
            assertThat(running).isBetween(1L, 4L);
        } finally {
            hold.countDown();
        }
        Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> {
            connectors.startDueSyncs();
            return ids.stream().allMatch(id -> "succeeded".equals(connectors.get(id).sync().status()));
        });
    }

    @Test
    void aRunThatRejectedADocumentDoesntVouchForPermissions() {
        var foreign = new Acl(List.of("t:somewhere-else:all"));
        pages(new SyncPage(List.of(doc("a", 1, "A", foreign), doc(tenant.slug(), "b", 1L, "B")), List.of(),
                SyncCursor.START, false));
        var result = connectors.syncNow(connector.id(), true);
        assertThat(result.stats().rejected()).isEqualTo(1);
        assertThat(connectors.get(connector.id()).sync().permissionsSyncedAt()).isNull();

        pages(docs("c", 1L, "C"));
        connectors.syncNow(connector.id(), true);
        assertThat(connectors.get(connector.id()).sync().permissionsSyncedAt()).isNotNull();
    }

    @Test
    void permissionOnlyChangesAreAppliedWithoutAVersionBump() {
        pages(docs("a", 1L, "A"));
        connectors.syncNow(connector.id());
        var hrOnly = new Acl(List.of("g:" + tenant.slug() + ":hr"));
        pages(new SyncPage(List.of(doc("a", 1, "A", hrOnly)), List.of(), SyncCursor.START, false));
        jdbc.sql("UPDATE sync_cursor SET cursor = NULL WHERE connector_id = ?").param(connector.id()).update();

        var result = connectors.syncNow(connector.id());

        assertThat(result.stats().permissionsUpdated()).isEqualTo(1);
        assertThat(acl("a")).isEqualTo("[\"g:" + tenant.slug() + ":hr\"]");
        assertThat(events.forTenant(tenant.id())).extracting(e -> e.change().name())
                .containsExactly("CREATED", "PERMISSIONS");
    }

    @Test
    void incompletePermissionsQuarantineUntilKnown() {
        pages(new SyncPage(List.of(doc(tenant.slug(), "a", 1L, "A").withIncompletePermissions("403 on sharing")),
                List.of(), SyncCursor.START, false));
        var first = connectors.syncNow(connector.id());
        assertThat(first.stats().quarantined()).isEqualTo(1);
        assertThat(acl("a")).isEqualTo("[]");

        pages(docs("a", 1L, "A"));
        jdbc.sql("UPDATE sync_cursor SET cursor = NULL WHERE connector_id = ?").param(connector.id()).update();
        connectors.syncNow(connector.id());
        assertThat(acl("a")).isEqualTo("[\"t:" + tenant.slug() + ":all\"]");
    }

    @Test
    void reconcileSweepsUnseenDocumentsButOnlyWhenThePassCompletes() {
        pages(docs("a", 1L, "A", "b", 1L, "B"));
        connectors.syncNow(connector.id());

        // a full pass that no longer contains "b", failing on its second page
        pages(docs("a", 1L, "A").withSweeps(List.of(SyncPage.SweepScope.everything())), docs("c", 1L, "C"));
        script.failAtPage = 1;
        var failed = connectors.syncNow(connector.id(), true);
        assertThat(failed.status()).isEqualTo(SyncResult.Status.FAILED);
        assertThat(liveDocuments()).isEqualTo(2); // nothing swept

        // resumes at page 1 in the same run, so "a" (seen before the failure) still counts
        var resumed = connectors.syncNow(connector.id(), true);
        assertThat(resumed.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(resumed.runId()).isEqualTo(failed.runId());
        assertThat(resumed.stats().deleted()).isEqualTo(1);
        assertThat(liveDocuments()).isEqualTo(2); // a and c
    }

    @Test
    void authFailureMarksTheConnectorForReauthorization() {
        pages(docs("a", 1L, "A"));
        script.failures.add(ConnectorException.auth("token revoked"));
        var result = connectors.syncNow(connector.id());
        assertThat(result.status()).isEqualTo(SyncResult.Status.FAILED);
        assertThat(connectors.get(connector.id()).authState()).isEqualTo("reauthorization_required");
        assertThat(script.cursorsSeen).hasSize(1); // not retried
    }

    @Test
    void retryAfterIsHonoured() {
        pages(docs("a", 1L, "A"));
        script.failures.add(ConnectorException.rateLimited("429", Duration.ofMillis(300)));
        long start = System.nanoTime();
        var result = connectors.syncNow(connector.id());
        assertThat(result.stats().rateLimited()).isEqualTo(1);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(300));
    }

    @Test
    void runsAreRecorded() {
        pages(docs("a", 1L, "A"));
        connectors.syncNow(connector.id());
        var runs = connectors.runs(connector.id(), 5);
        assertThat(runs).hasSize(1);
        assertThat(runs.getFirst()).containsEntry("status", "succeeded").containsEntry("mode", "incremental")
                .containsKey("durationMs");
    }

    String acl(String id) {
        return jdbc.sql("SELECT acl::text FROM document WHERE tenant_id = ? AND external_id = ?")
                .params(tenant.id(), id).query(String.class).single();
    }

    @Test
    void disabledConnectorCannotBeStarted() {
        var disabled = connectors.create(new CreateConnector(ConnectorTestSupport.newTenant(tenants).slug(), "fake",
                "off", Map.of(), Map.of(), false, null));
        assertThatThrownBy(() -> connectors.startSync(disabled.id())).isInstanceOf(ConnectorErrors.Conflict.class)
                .hasMessageContaining("disabled");
    }
}
