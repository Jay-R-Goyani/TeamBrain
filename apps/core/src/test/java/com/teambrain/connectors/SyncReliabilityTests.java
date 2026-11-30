package com.teambrain.connectors;

import static com.teambrain.connectors.ConnectorTestSupport.doc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.internal.SyncHousekeeping;
import com.teambrain.connectors.spi.ConnectorException;
import com.teambrain.connectors.spi.SourceDocument;
import com.teambrain.connectors.spi.SyncCursor;
import com.teambrain.connectors.spi.SyncPage;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

/** Failure handling around syncs: backoff, rejected credentials, limits, interrupted runs, purges. */
@IntegrationTest
@Import(ConnectorTestSupport.class)
@TestPropertySource(properties = {"teambrain.connectors.retry-backoff=PT0.01S", "teambrain.connectors.page-retries=2"})
class SyncReliabilityTests {

    @Autowired
    ConnectorService connectors;

    @Autowired
    FakeConnectorFactory fake;

    @Autowired
    Tenants tenants;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    SyncHousekeeping housekeeping;

    Tenant tenant;
    ConnectorView connector;
    FakeConnectorFactory.Script script;
    final List<UUID> created = new ArrayList<>();

    // connectors left enabled (some never synced) would compete for the scheduler's slots in later tests
    @AfterEach
    void disableConnectors() {
        Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> connectors.runningSyncs() == 0);
        jdbc.sql("UPDATE connector SET enabled = false WHERE id IN (:ids)").param("ids", created).update();
    }

    @BeforeEach
    void setUp() {
        tenant = ConnectorTestSupport.newTenant(tenants);
        connector = connectors.create(new CreateConnector(tenant.slug(), "fake", "fake-source", Map.of(),
                Map.of("apiToken", "s3cr3t-token-value"), true, null));
        script = fake.script(connector.id());
        created.add(connector.id());
    }

    SyncPage docs(Object... idVersionText) {
        var list = new ArrayList<SourceDocument>();
        for (int i = 0; i < idVersionText.length; i += 3) {
            list.add(doc(tenant.slug(), (String) idVersionText[i], (Long) idVersionText[i + 1],
                    (String) idVersionText[i + 2]));
        }
        return new SyncPage(list, List.of(), SyncCursor.START, true);
    }

    void pages(SyncPage... pages) {
        script.pages.clear();
        script.pages.addAll(List.of(pages));
    }

    ConnectorView.SyncStatus sync() {
        return connectors.get(connector.id()).sync();
    }

    Map<String, Object> cursorRow() {
        return jdbc.sql("SELECT reconcile_cursor, reconcile_run_id, reconcile_failures FROM sync_cursor "
                + "WHERE connector_id = ?").param(connector.id()).query().singleRow();
    }

    /**
     * Ticks the scheduler until it has run our connector (other tests' connectors may be due too,
     * and a tick starts only a few), and returns that run once finished.
     */
    Map<String, Object> awaitScheduledRun(Instant after) {
        return Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> {
            connectors.startDueSyncs();
            // the first one after `after` (more may follow: a reconcile doesn't count as an incremental attempt)
            var first = connectors.runs(connector.id(), 20).stream()
                    .filter(r -> "schedule".equals(r.get("trigger")) && ((Instant) r.get("startedAt")).isAfter(after))
                    .reduce((newer, older) -> older).orElse(null);
            return first == null || "running".equals(first.get("status")) ? null : first;
        }, r -> r != null);
    }

    void makeEverythingDue() {
        jdbc.sql("""
                UPDATE sync_cursor SET last_attempt_at = now() - interval '1 day',
                    last_success_at = now() - interval '1 day', last_reconcile_success_at = now() - interval '1 day'
                WHERE connector_id = ?""").param(connector.id()).update();
    }

    @Test
    void reconcileBackoffGrowsWithFailuresAndIsCappedByTheReconcileInterval() {
        var now = Instant.parse("2026-11-30T12:00:00Z");
        var every = Duration.ofMinutes(5);
        var reconcileEvery = Duration.ofMinutes(30);
        assertThat(ConnectorService.reconcileBackingOff(status(0, now), every, reconcileEvery, now)).isFalse();
        // 1 failure: 10 minutes, 2: 20 minutes, 3+: the reconcile interval (30)
        assertThat(ConnectorService.reconcileBackingOff(status(1, now.minus(Duration.ofMinutes(9))), every,
                reconcileEvery, now)).isTrue();
        assertThat(ConnectorService.reconcileBackingOff(status(1, now.minus(Duration.ofMinutes(10))), every,
                reconcileEvery, now)).isFalse();
        assertThat(ConnectorService.reconcileBackingOff(status(2, now.minus(Duration.ofMinutes(19))), every,
                reconcileEvery, now)).isTrue();
        assertThat(ConnectorService.reconcileBackingOff(status(7, now.minus(Duration.ofMinutes(29))), every,
                reconcileEvery, now)).isTrue();
        assertThat(ConnectorService.reconcileBackingOff(status(7, now.minus(Duration.ofMinutes(30))), every,
                reconcileEvery, now)).isFalse();
    }

    static ConnectorView.SyncStatus status(int reconcileFailures, Instant lastReconcileAt) {
        return new ConnectorView.SyncStatus("failed", null, null, null, reconcileFailures, Map.of(), lastReconcileAt,
                null, null, reconcileFailures);
    }

    @Test
    void aFailingReconcileBacksOffSoIncrementalSyncsKeepRunning() {
        pages(docs("a", 1L, "A"));
        connectors.syncNow(connector.id());
        connectors.update(connector.id(), new UpdateConnector(null, null, null, 60, 300, false, false));
        makeEverythingDue();

        script.failures.add(ConnectorException.permanent("search endpoint broken"));
        assertThat(connectors.syncNow(connector.id(), true).status()).isEqualTo(SyncResult.Status.FAILED);
        assertThat(sync().reconcileFailures()).isEqualTo(1);

        // the reconcile is overdue, but it just failed: the scheduler runs an incremental sync instead
        jdbc.sql("UPDATE sync_cursor SET last_attempt_at = now() - interval '1 day' WHERE connector_id = ?")
                .param(connector.id()).update();
        var incremental = awaitScheduledRun(Instant.now().minusSeconds(1));
        assertThat(incremental).containsEntry("mode", "incremental").containsEntry("status", "succeeded");

        // once the backoff has passed, the reconcile is tried again, and its success resets the count
        jdbc.sql("""
                UPDATE sync_cursor SET last_reconcile_at = now() - interval '1 hour',
                    last_attempt_at = now() - interval '1 day' WHERE connector_id = ?""").param(connector.id()).update();
        // (it resumes the failed pass, so its run is the manual one from above)
        Instant lastReconciled = sync().lastReconcileSuccessAt();
        Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> {
            connectors.startDueSyncs();
            return sync().lastReconcileSuccessAt().isAfter(lastReconciled);
        });
        assertThat(sync().reconcileFailures()).isZero();
    }

    @Test
    void aReconcileThatKeepsFailingStartsItsPassOver() {
        pages(docs("a", 1L, "A"), docs("b", 1L, "B"));
        UUID firstRun = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            script.failAtPage = 1;  // page 0 goes through, so there is a position to resume from
            var result = connectors.syncNow(connector.id(), true);
            assertThat(result.status()).isEqualTo(SyncResult.Status.FAILED);
            if (attempt == 1) {
                firstRun = result.runId();
            } else {
                assertThat(result.runId()).as("resumed in the same pass").isEqualTo(firstRun);
            }
            var row = cursorRow();
            assertThat(row.get("reconcile_failures")).isEqualTo(attempt);
            if (attempt < 3) {
                assertThat(row.get("reconcile_cursor")).as("kept to resume, attempt " + attempt).isNotNull();
            } else {
                assertThat(row.get("reconcile_cursor")).as("dropped after 3 failures").isNull();
            }
        }
        assertThat(cursorRow().get("reconcile_run_id")).isNull();
        // the next attempt is a fresh pass from the beginning
        var fresh = connectors.syncNow(connector.id(), true);
        assertThat(fresh.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(fresh.runId()).isNotEqualTo(firstRun);
        assertThat(script.cursorsSeen.getLast()).isEqualTo("1");
        assertThat(cursorRow().get("reconcile_failures")).isEqualTo(0);
    }

    @Test
    void rejectedCredentialsStopScheduledWebhookAndLateCheckCallsUntilFixed() throws Exception {
        pages(docs("a", 1L, "A"));
        script.failures.add(ConnectorException.auth("token revoked"));
        connectors.syncNow(connector.id());
        assertThat(connectors.get(connector.id()).authState()).isEqualTo("reauthorization_required");

        makeEverythingDue();
        script.started = new CountDownLatch(1);
        connectors.startDueSyncs();
        assertThat(script.started.await(1, TimeUnit.SECONDS)).as("scheduler left it alone").isFalse();
        assertThatThrownBy(() -> connectors.startSync(connector.id(), false, "webhook"))
                .isInstanceOf(ConnectorErrors.Conflict.class).hasMessageContaining("credentials");
        script.permissions = id -> {
            throw new AssertionError("the source must not be asked");
        };
        assertThat(connectors.checkPermissions(tenant.id(), connector.id(), "a").status().name())
                .isEqualTo("UNAVAILABLE");

        // new secrets: worth trying again
        connectors.putSecrets(connector.id(), Map.of("apiToken", "a-new-token-value"));
        assertThat(connectors.get(connector.id()).authState()).isEqualTo("not_required");

        // a manual sync still tries while credentials are rejected, and its success clears the state
        script.failures.add(ConnectorException.auth("still bad"));
        connectors.syncNow(connector.id());
        assertThat(connectors.get(connector.id()).authState()).isEqualTo("reauthorization_required");
        assertThat(connectors.syncNow(connector.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(connectors.get(connector.id()).authState()).isEqualTo("not_required");
    }

    @Test
    void manualAndWebhookSyncsCountAgainstTheServersSyncLimit() {
        // syncs other tests started in the background count too
        Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> connectors.runningSyncs() == 0);
        var hold = new CountDownLatch(1);
        var ids = new ArrayList<UUID>();
        ConnectorErrors.Busy busy = null;
        try {
            for (int i = 0; i < 10 && busy == null; i++) {
                var c = connectors.create(new CreateConnector(ConnectorTestSupport.newTenant(tenants).slug(), "fake",
                        "busy-" + i, Map.of(), Map.of(), true, null));
                created.add(c.id());
                fake.script(c.id()).pause = hold;
                try {
                    connectors.startSync(c.id());
                    ids.add(c.id());
                } catch (ConnectorErrors.Busy e) {
                    busy = e;
                }
            }
            assertThat(busy).as("refused once the limit was reached").isNotNull();
            assertThat(busy.getMessage()).contains("try again");
            assertThat(busy).isInstanceOf(ConnectorErrors.Conflict.class); // 409 for the admin API
            assertThat(connectors.runningSyncs()).isEqualTo(4);
            assertThatThrownBy(() -> connectors.startSync(connector.id(), false, "webhook"))
                    .isInstanceOf(ConnectorErrors.Busy.class);
            assertThatThrownBy(() -> connectors.syncNow(connector.id())).isInstanceOf(ConnectorErrors.Busy.class);
            assertThat(connectors.startDueSyncs()).isZero();
        } finally {
            hold.countDown();
        }
        Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> connectors.runningSyncs() == 0
                && ids.stream().allMatch(id -> "succeeded".equals(connectors.get(id).sync().status())));
    }

    @Test
    void runsLeftRunningByAStoppedInstanceAreMarkedFailed() throws Exception {
        pages(docs("a", 1L, "A"));
        UUID stuck = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO sync_run (id, connector_id, tenant_id, mode, trigger, status, started_at)
                VALUES (?, ?, ?, 'incremental', 'schedule', 'running', now() - interval '1 hour')""")
                .params(stuck, connector.id(), tenant.id()).update();
        jdbc.sql("UPDATE sync_cursor SET status = 'running' WHERE connector_id = ?").param(connector.id()).update();

        // another connector is syncing right now on a live instance (it holds the lock): left alone
        var live = connectors.create(new CreateConnector(ConnectorTestSupport.newTenant(tenants).slug(), "fake",
                "live", Map.of(), Map.of(), true, null));
        created.add(live.id());
        var liveScript = fake.script(live.id());
        var hold = new CountDownLatch(1);
        liveScript.pause = hold;
        liveScript.started = new CountDownLatch(1);
        connectors.startSync(live.id());
        try {
            assertThat(liveScript.started.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(housekeeping.failInterruptedRuns()).isPositive();

            var run = jdbc.sql("SELECT status, error, finished_at IS NOT NULL AS finished FROM sync_run WHERE id = ?")
                    .param(stuck).query().singleRow();
            assertThat(run).containsEntry("status", "failed").containsEntry("error", "interrupted (instance stopped)")
                    .containsEntry("finished", true);
            assertThat(sync().status()).isEqualTo("failed");
            assertThat(connectors.get(live.id()).sync().status()).isEqualTo("running");
        } finally {
            hold.countDown();
        }
        Awaitility.await().atMost(Duration.ofSeconds(10))
                .until(() -> "succeeded".equals(connectors.get(live.id()).sync().status()));
        // and the connector syncs normally afterwards
        assertThat(connectors.syncNow(connector.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
    }

    @Test
    void housekeepingPurgesOldRowsButKeepsEachConnectorsLatestRuns() {
        for (int i = 0; i < 25; i++) {
            jdbc.sql("""
                    INSERT INTO sync_run (id, connector_id, tenant_id, mode, trigger, status, started_at, finished_at)
                    VALUES (gen_random_uuid(), ?, ?, 'incremental', 'schedule', 'succeeded',
                        now() - make_interval(days => ?), now() - make_interval(days => ?))""")
                    .params(connector.id(), tenant.id(), 100 + i, 100 + i).update();
        }
        jdbc.sql("""
                INSERT INTO oauth_state (state_hash, connector_id, tenant_id, expires_at) VALUES
                    (?, ?, ?, now() - interval '1 hour'), (?, ?, ?, now() + interval '1 hour')""")
                .params("expired-" + connector.id(), connector.id(), tenant.id(),
                        "pending-" + connector.id(), connector.id(), tenant.id()).update();
        jdbc.sql("""
                INSERT INTO webhook_event (connector_id, tenant_id, event_key, event_type, received_at, processed_at)
                VALUES (:c, :t, 'old', 'x', now() - interval '40 days', now() - interval '40 days'),
                       (:c, :t, 'recent', 'x', now() - interval '1 day', now() - interval '1 day'),
                       (:c, :t, 'unprocessed', 'x', now() - interval '40 days', NULL)""")
                .param("c", connector.id()).param("t", tenant.id()).update();

        housekeeping.purge();

        assertThat(jdbc.sql("SELECT count(*) FROM sync_run WHERE connector_id = ?").param(connector.id())
                .query(Long.class).single()).isEqualTo(20);
        assertThat(jdbc.sql("SELECT state_hash FROM oauth_state WHERE connector_id = ?").param(connector.id())
                .query(String.class).list()).containsExactly("pending-" + connector.id());
        assertThat(jdbc.sql("SELECT event_key FROM webhook_event WHERE connector_id = ? ORDER BY 1")
                .param(connector.id()).query(String.class).list()).containsExactly("recent", "unprocessed");
    }

    @Test
    void suspendedWorkspacesAreNotSynced() throws Exception {
        pages(docs("a", 1L, "A"));
        tenants.setStatus(tenant.slug(), "suspended");
        try {
            assertThatThrownBy(() -> connectors.syncNow(connector.id())).isInstanceOf(ConnectorErrors.Conflict.class)
                    .hasMessageContaining("suspended");
            assertThatThrownBy(() -> connectors.startSync(connector.id(), false, "webhook"))
                    .isInstanceOf(ConnectorErrors.Conflict.class).hasMessageContaining("suspended");
            makeEverythingDue();
            script.started = new CountDownLatch(1);
            connectors.startDueSyncs();
            assertThat(script.started.await(1, TimeUnit.SECONDS)).as("scheduler skipped it").isFalse();
        } finally {
            tenants.setStatus(tenant.slug(), "active");
        }
        assertThat(connectors.syncNow(connector.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
    }

    @Test
    void itemsTheConnectorCouldNotReadAreRejectedButNotSwept() {
        pages(docs("a", 1L, "A", "b", 1L, "B"));
        connectors.syncNow(connector.id());

        // a full pass in which "b" exists but couldn't be read, and one item without a readable id
        pages(new SyncPage(List.of(doc(tenant.slug(), "a", 1L, "A")), List.of(), SyncCursor.START, false)
                .withSweeps(List.of(SyncPage.SweepScope.everything())).withSkipped(List.of("b", "")));
        var result = connectors.syncNow(connector.id(), true);

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().rejected()).isEqualTo(2);
        assertThat(result.stats().deleted()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM document WHERE tenant_id = ? AND deleted_at IS NULL")
                .param(tenant.id()).query(Long.class).single()).isEqualTo(2);
        assertThat(sync().permissionsSyncedAt()).isNull();
    }
}
