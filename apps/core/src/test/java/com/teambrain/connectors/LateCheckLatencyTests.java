package com.teambrain.connectors;

import static com.teambrain.connectors.fakes.FakeDrive.user;
import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.fakes.ConnectorFixtures;
import com.teambrain.connectors.fakes.FakeDrive;
import com.teambrain.connectors.fakes.FakeSources;
import com.teambrain.documents.DocumentAccess;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.IdentitySnapshot;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.permissions.AccessDecision.Reason;
import com.teambrain.permissions.UserRef;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

/**
 * Sources that are slow to answer a permission check (Confluence and Jira need several calls) must not
 * hide documents needlessly: per-source timeouts, a page's checks in parallel, and a check that missed
 * its timeout still storing the answer for the next request. None of it may grant more than the source.
 */
@IntegrationTest
@Import({ConnectorTestSupport.class, FakeSources.class})
@TestPropertySource(properties = {
        "teambrain.permissions.source-check-timeout=PT0.2S",
        // Drive stands in for a slow source type here: it gets its own, longer budget
        "teambrain.permissions.source-check-timeouts.gdrive=PT1.5S",
        "teambrain.permissions.source-check-timeouts.confluence=PT0.1S"})
class LateCheckLatencyTests {

    @Autowired
    ConnectorService connectors;
    @Autowired
    Tenants tenants;
    @Autowired
    IdentityImport identityImport;
    @Autowired
    DocumentAccess access;
    @Autowired
    JdbcClient jdbc;

    Tenant tenant;
    UserRef alice;
    UserRef bob;
    FakeDrive drive;
    ConnectorView gdrive;

    @BeforeEach
    void setUp() {
        FakeSources.API.reset();
        tenant = ConnectorTestSupport.newTenant(tenants);
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        identityImport.importSnapshot(tenant.slug(), tenant.name(), new IdentitySnapshot(List.of(
                new IdentitySnapshot.User(a, "alice@kayzen.test", "alice", null, Map.of()),
                new IdentitySnapshot.User(b, "bob@kayzen.test", "bob", null, Map.of())), List.of(), List.of()));
        alice = new UserRef(tenant.id(), a);
        bob = new UserRef(tenant.id(), b);
        drive = new FakeDrive();
        drive.install(FakeSources.API);
    }

    List<UUID> filesSharedWithAlice(int n) {
        for (int i = 0; i < n; i++) {
            var f = drive.file("f-" + i, "Plan " + i);
            f.content = "plan " + i;
            f.permissions.add(user("p-alice", "alice@kayzen.test"));
        }
        gdrive = connectors.create(new CreateConnector(tenant.slug(), "gdrive", "Drive", Map.of("clientId", "c"),
                Map.of("clientSecret", "s"), true, null));
        connectors.completeAuthorization(ConnectorFixtures.state(connectors.authorizationUrl(gdrive.id())), "good-code");
        assertThat(connectors.syncNow(gdrive.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        var ids = new ArrayList<UUID>();
        for (int i = 0; i < n; i++) {
            ids.add(jdbc.sql("SELECT id FROM document WHERE tenant_id = ? AND source = 'gdrive' AND external_id = ?")
                    .params(tenant.id(), "f-" + i).query(UUID.class).single());
        }
        return ids;
    }

    void makeStale() {
        jdbc.sql("UPDATE document SET acl_observed_at = now() - interval '20 minutes' WHERE connector_id = ?")
                .param(gdrive.id()).update();
        jdbc.sql("UPDATE sync_cursor SET permissions_synced_at = now() - interval '20 minutes' WHERE connector_id = ?")
                .param(gdrive.id()).update();
    }

    Instant observedAt(UUID doc) {
        return jdbc.sql("SELECT acl_observed_at FROM document WHERE id = ?").param(doc).query(Instant.class).single();
    }

    @Test
    void aSourceTypeWithItsOwnBudgetIsWaitedForLonger() {
        UUID doc = filesSharedWithAlice(1).getFirst();
        // each Drive request takes 300 ms: well over the default 200 ms, within Drive's 1.5 s here
        drive.delayMillis = 300;
        makeStale();
        assertThat(access.canRead(alice, doc).reason()).isEqualTo(Reason.GRANTED_AFTER_SOURCE_CHECK);
    }

    @Test
    void aPageOfStaleDocumentsIsCheckedInParallel() {
        var docs = filesSharedWithAlice(6);
        drive.delayMillis = 150;
        makeStale();
        long start = System.nanoTime();
        var decisions = access.canReadAll(alice, docs);
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertThat(decisions.values()).allSatisfy(d -> assertThat(d.reason())
                .isEqualTo(Reason.GRANTED_AFTER_SOURCE_CHECK));
        // one at a time this is 6 checks x 2+ requests x 150 ms > 1.8 s
        assertThat(ms).isLessThan(1_200);
        // the same rules: bob isn't in any ACL, in parallel or not
        assertThat(access.canReadAll(bob, docs).values()).allSatisfy(d -> assertThat(d.allowed()).isFalse());
    }

    @Test
    void aCheckThatMissedItsTimeoutStillStoresTheAnswerForTheNextRequest() {
        UUID doc = filesSharedWithAlice(1).getFirst();
        drive.delayMillis = 2_000;  // over Drive's 1.5 s budget, within the 10 s background limit
        makeStale();
        Instant before = observedAt(doc);

        assertThat(access.canRead(alice, doc).reason()).isEqualTo(Reason.SOURCE_TIMEOUT);
        Awaitility.await().atMost(Duration.ofSeconds(8)).until(() -> observedAt(doc).isAfter(before));

        // fresh now: granted from the stored ACL without asking Drive again
        drive.delayMillis = 0;
        int calls = FakeSources.API.calls("GET", "/google/drive/v3/files/f-0/permissions").size();
        assertThat(access.canRead(alice, doc).reason()).isEqualTo(Reason.GRANTED);
        assertThat(FakeSources.API.calls("GET", "/google/drive/v3/files/f-0/permissions")).hasSize(calls);
    }

    @Test
    void aLateAnswerThatRevokesAccessIsStoredToo() {
        UUID doc = filesSharedWithAlice(1).getFirst();
        drive.files.get("f-0").permissions.clear();
        drive.files.get("f-0").permissions.add(user("p-bob", "bob@kayzen.test"));
        drive.delayMillis = 2_000;
        makeStale();
        assertThat(access.canRead(alice, doc).allowed()).isFalse();
        Awaitility.await().atMost(Duration.ofSeconds(8)).until(() -> access.describe(tenant.id(), doc).orElseThrow()
                .acl().equals(List.of("i:" + tenant.slug() + ":gdrive:p-bob")));
        drive.delayMillis = 0;
        assertThat(access.canRead(alice, doc).allowed()).isFalse();
    }
}
