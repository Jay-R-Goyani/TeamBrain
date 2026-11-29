package com.teambrain.connectors;

import static com.teambrain.connectors.fakes.FakeDrive.user;
import static com.teambrain.connectors.fakes.FakeSlack.message;
import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.fakes.ConnectorFixtures;
import com.teambrain.connectors.fakes.FakeDrive;
import com.teambrain.connectors.fakes.FakeSlack;
import com.teambrain.connectors.fakes.FakeSources;
import com.teambrain.connectors.spi.SourceDocument;
import com.teambrain.connectors.spi.SyncCursor;
import com.teambrain.connectors.spi.SyncPage;
import com.teambrain.documents.DocumentAccess;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.IdentitySnapshot;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.identity.Users;
import com.teambrain.permissions.AccessDecision.Reason;
import com.teambrain.permissions.Acl;
import com.teambrain.permissions.UserRef;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * How long a revoked user keeps seeing a document, measured: from the moment the source (or
 * TeamBrain's identity data) changes until visibleDocuments/canRead stop returning it. Each
 * scenario runs 20 times against the fake APIs.
 *
 * <p>What this measures is TeamBrain's own processing (sync, invalidation, query). It does not
 * include waiting for the scheduler to start the next sync (interval + tick, configured, not
 * measured here) or real network latency to Google/Slack.
 */
@IntegrationTest
@Import({ConnectorTestSupport.class, FakeSources.class})
class RevocationFreshnessTests {

    static final int RUNS = 20;
    static final Path REPORT = Path.of("build/reports/revocation-freshness.txt");

    @Autowired
    ConnectorService connectors;
    @Autowired
    Tenants tenants;
    @Autowired
    IdentityImport identityImport;
    @Autowired
    Users users;
    @Autowired
    DocumentAccess access;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    FakeConnectorFactory fakeFactory;

    Tenant tenant;
    UUID alice;

    @BeforeAll
    static void freshReport() throws IOException {
        Files.deleteIfExists(REPORT);
    }

    @BeforeEach
    void setUp() {
        FakeSources.API.reset();
        tenant = ConnectorTestSupport.newTenant(tenants);
        alice = UUID.randomUUID();
        importAlice(List.of(), List.of());
    }

    void importAlice(List<IdentitySnapshot.Group> groups, List<IdentitySnapshot.Membership> memberships) {
        identityImport.importSnapshot(tenant.slug(), tenant.name(), new IdentitySnapshot(
                List.of(new IdentitySnapshot.User(alice, "alice@kayzen.test", "Alice", null, Map.of())), groups, memberships));
    }

    UserRef alice() {
        return new UserRef(tenant.id(), alice);
    }

    UUID docId(String source, String externalId) {
        return jdbc.sql("SELECT id FROM document WHERE tenant_id = ? AND source = ? AND external_id = ?")
                .params(tenant.id(), source, externalId).query(UUID.class).single();
    }

    boolean sees(UUID doc) {
        return access.visibleDocuments(alice(), null).stream().anyMatch(d -> d.id().equals(doc))
                || access.canRead(alice(), doc).allowed();
    }

    /** Runs {@code change}, then {@code propagate}, and times until {@code gone} holds (10 s limit). */
    static long measure(Runnable change, Runnable propagate, BooleanSupplier gone) {
        change.run();
        long start = System.nanoTime();
        propagate.run();
        while (!gone.getAsBoolean()) {
            if (System.nanoTime() - start > 10_000_000_000L) {
                return -1;
            }
            Thread.onSpinWait();
        }
        return (System.nanoTime() - start) / 1_000_000;
    }

    static void report(String scenario, List<Long> millis) throws IOException {
        var ok = millis.stream().filter(m -> m >= 0).sorted().toList();
        String line = String.format(Locale.ROOT, "%-58s n=%d revoked=%d p50=%dms p95=%dms max=%dms%n", scenario,
                millis.size(), ok.size(), percentile(ok, 50), percentile(ok, 95), ok.isEmpty() ? -1 : ok.getLast());
        System.out.print("Revocation: " + line);
        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        assertThat(ok).as(scenario + ": every revocation took effect").hasSize(millis.size());
    }

    static long percentile(List<Long> sorted, int p) {
        if (sorted.isEmpty()) {
            return -1;
        }
        int index = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    FakeDrive drive() {
        var drive = new FakeDrive();
        drive.install(FakeSources.API);
        for (int i = 0; i < RUNS; i++) {
            var f = drive.file("f-" + i, "File " + i);
            f.content = "x";
            f.permissions.add(user("p-alice", "alice@kayzen.test"));
        }
        return drive;
    }

    ConnectorView authorizedDrive() {
        var c = connectors.create(new CreateConnector(tenant.slug(), "gdrive", "Drive", Map.of("clientId", "c"),
                Map.of("clientSecret", "s"), true, null));
        connectors.completeAuthorization(ConnectorFixtures.state(connectors.authorizationUrl(c.id())), "good-code");
        connectors.syncNow(c.id());
        return c;
    }

    @Test
    void driveShareRemovedThenIncrementalSync() throws IOException {
        var drive = drive();
        var c = authorizedDrive();
        var times = new ArrayList<Long>();
        for (int i = 0; i < RUNS; i++) {
            String id = "f-" + i;
            UUID doc = docId("gdrive", id);
            assertThat(sees(doc)).isTrue();
            times.add(measure(() -> {
                drive.files.get(id).permissions.clear();
                drive.files.get(id).version++;
                drive.changed(id);
            }, () -> connectors.syncNow(c.id()), () -> !sees(doc)));
        }
        report("Drive share removed -> incremental sync", times);
    }

    @Test
    void driveShareRemovedFoundByTheLateCheckOnAStaleDocument() throws IOException {
        var drive = drive();
        var c = authorizedDrive();
        var times = new ArrayList<Long>();
        for (int i = 0; i < RUNS; i++) {
            String id = "f-" + i;
            UUID doc = docId("gdrive", id);
            assertThat(access.canRead(alice(), doc).allowed()).isTrue();
            times.add(measure(() -> {
                drive.files.get(id).permissions.clear();   // no change event: the sync doesn't know
                jdbc.sql("UPDATE document SET acl_observed_at = now() - interval '20 minutes' WHERE id = ?").param(doc).update();
                jdbc.sql("UPDATE sync_cursor SET permissions_synced_at = now() - interval '20 minutes' WHERE connector_id = ?")
                        .param(c.id()).update();
            }, () -> { }, () -> access.canRead(alice(), doc).reason() == Reason.REVOKED_AT_SOURCE));
        }
        report("Drive share removed -> late check asks the source (stale)", times);
    }

    @Test
    void slackPrivateChannelMemberRemovedThenSync() throws IOException {
        var slack = new FakeSlack();
        slack.install(FakeSources.API);
        slack.user("U1", "alice@kayzen.test");
        long ts = Instant.now().minusSeconds(3600).getEpochSecond();
        for (int i = 0; i < RUNS; i++) {
            slack.channel("G" + i, "private-" + i, true, "U1").messages.add(message(ts + ".0001" + (10 + i), "U1", "m"));
        }
        var c = connectors.create(new CreateConnector(tenant.slug(), "slack", "Slack",
                Map.of("authMode", "token", "includePrivateChannels", true),
                Map.of("botToken", "xoxb-test-token", "signingSecret", "x"), true, null));
        connectors.syncNow(c.id());
        var times = new ArrayList<Long>();
        for (int i = 0; i < RUNS; i++) {
            String channel = "G" + i;
            UUID doc = docId("slack", channel + "/" + ts + ".0001" + (10 + i));
            assertThat(sees(doc)).isTrue();
            times.add(measure(() -> slack.channels.get(channel).members.remove("U1"),
                    () -> connectors.syncNow(c.id()), () -> !sees(doc)));
        }
        report("Slack private channel membership removed -> sync", times);
    }

    @Test
    void teamBrainGroupRemovalAndUserDisableTakeEffectImmediately() throws IOException {
        var groups = new ArrayList<IdentitySnapshot.Group>();
        var memberships = new ArrayList<IdentitySnapshot.Membership>();
        var docs = new ArrayList<UUID>();
        var c = connectors.create(new CreateConnector(tenant.slug(), "fake", "fake", Map.of(), Map.of(), true, null));
        for (int i = 0; i < RUNS; i++) {
            groups.add(new IdentitySnapshot.Group(UUID.randomUUID(), "team-" + i, "Team " + i, null, null));
            memberships.add(IdentitySnapshot.Membership.user("team-" + i, "alice@kayzen.test"));
        }
        importAlice(groups, memberships);
        var page = new ArrayList<SourceDocument>();
        for (int i = 0; i < RUNS; i++) {
            page.add(ConnectorTestSupport.doc("team-doc-" + i, 1, "x",
                    new Acl(List.of("g:" + tenant.slug() + ":team-" + i))));
        }
        fakeFactory.script(c.id()).pages.add(new SyncPage(page, List.of(), SyncCursor.START, false));
        connectors.syncNow(c.id());
        for (int i = 0; i < RUNS; i++) {
            docs.add(docId("fake", "team-doc-" + i));
        }
        var times = new ArrayList<Long>();
        for (int i = 0; i < RUNS; i++) {
            UUID doc = docs.get(i);
            assertThat(sees(doc)).isTrue();
            var membership = memberships.get(i);
            times.add(measure(() -> memberships.remove(membership), () -> importAlice(groups, memberships),
                    () -> !sees(doc)));
            memberships.add(i, membership);
        }
        report("TeamBrain group membership removed -> identity import", times);

        importAlice(groups, memberships);
        var disable = new ArrayList<Long>();
        for (int i = 0; i < RUNS; i++) {
            UUID doc = docs.get(i);
            assertThat(sees(doc)).isTrue();
            disable.add(measure(() -> { }, () -> users.setStatus(tenant.id(), alice, "disabled"), () -> !sees(doc)));
            users.setStatus(tenant.id(), alice, "active");
        }
        report("User disabled", disable);
    }
}
