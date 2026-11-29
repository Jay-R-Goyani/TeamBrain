package com.teambrain.connectors;

import static com.teambrain.connectors.fakes.FakeDrive.user;
import static com.teambrain.connectors.fakes.FakeSlack.message;
import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.fakes.ConnectorFixtures;
import com.teambrain.connectors.fakes.FakeDrive;
import com.teambrain.connectors.fakes.FakeSlack;
import com.teambrain.connectors.fakes.FakeSources;
import com.teambrain.documents.DocumentAccess;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.IdentitySnapshot;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.permissions.AccessDecision.Reason;
import com.teambrain.permissions.AccessPrincipals;
import com.teambrain.permissions.UserRef;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The late check asking real connectors (against the fake APIs), and Slack private channels end to end. */
@IntegrationTest
@Import({ConnectorTestSupport.class, FakeSources.class})
class SourcePermissionCheckTests {

    @Autowired
    ConnectorService connectors;
    @Autowired
    Tenants tenants;
    @Autowired
    IdentityImport identityImport;
    @Autowired
    DocumentAccess access;
    @Autowired
    AccessPrincipals principals;
    @Autowired
    JdbcClient jdbc;

    Tenant tenant;
    Map<String, UUID> users;

    @BeforeEach
    void setUp() {
        FakeSources.API.reset();
        tenant = ConnectorTestSupport.newTenant(tenants);
        users = Map.of("alice", UUID.randomUUID(), "bob", UUID.randomUUID(), "ana", UUID.randomUUID(),
                "raj", UUID.randomUUID());
        var rows = users.entrySet().stream()
                .map(e -> new IdentitySnapshot.User(e.getValue(), e.getKey() + "@kayzen.test", e.getKey(), null, Map.of()))
                .toList();
        identityImport.importSnapshot(tenant.slug(), tenant.name(), new IdentitySnapshot(rows, List.of(), List.of()));
    }

    UserRef ref(String name) {
        return new UserRef(tenant.id(), users.get(name));
    }

    UUID docId(String source, String externalId) {
        return jdbc.sql("SELECT id FROM document WHERE tenant_id = ? AND source = ? AND external_id = ?")
                .params(tenant.id(), source, externalId).query(UUID.class).single();
    }

    void makeStale(UUID connectorId) {
        jdbc.sql("UPDATE document SET acl_observed_at = now() - interval '20 minutes' WHERE connector_id = ?")
                .param(connectorId).update();
        jdbc.sql("UPDATE sync_cursor SET permissions_synced_at = now() - interval '20 minutes' WHERE connector_id = ?")
                .param(connectorId).update();
    }

    // --- Google Drive --------------------------------------------------------------------------

    FakeDrive drive;
    ConnectorView gdrive;

    UUID driveFileSharedWithAlice() {
        drive = new FakeDrive();
        drive.install(FakeSources.API);
        var f = drive.file("f-1", "Plan");
        f.content = "plan";
        f.permissions.add(user("p-alice", "alice@kayzen.test"));
        gdrive = connectors.create(new CreateConnector(tenant.slug(), "gdrive", "Drive", Map.of("clientId", "c"),
                Map.of("clientSecret", "s"), true, null));
        connectors.completeAuthorization(ConnectorFixtures.state(connectors.authorizationUrl(gdrive.id())), "good-code");
        assertThat(connectors.syncNow(gdrive.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        return docId("gdrive", "f-1");
    }

    @Test
    void driveDocumentsJustReadAreFreshWithoutAskingTheSource() {
        UUID doc = driveFileSharedWithAlice();
        // Drive doesn't vouch for every document after an incremental run (inherited sharing changes
        // may not show up in the change feed), only for what it just read, and after a reconcile
        assertThat(connectors.get(gdrive.id()).sync().permissionsSyncedAt()).isNull();
        int before = FakeSources.API.calls("GET", "/google/drive/v3/files/f-1/permissions").size();
        assertThat(access.canRead(ref("alice"), doc).reason()).isEqualTo(Reason.GRANTED);
        assertThat(access.canRead(ref("bob"), doc).reason()).isEqualTo(Reason.NOT_IN_ACL);
        assertThat(FakeSources.API.calls("GET", "/google/drive/v3/files/f-1/permissions")).hasSize(before);
    }

    @Test
    void driveStaleCheckConfirmsRevokesDeletesAndQuarantines() {
        UUID doc = driveFileSharedWithAlice();

        makeStale(gdrive.id());
        assertThat(access.canRead(ref("alice"), doc).reason()).isEqualTo(Reason.GRANTED_AFTER_SOURCE_CHECK);

        // alice removed from the share, bob added: the stored ACL follows, and bob still isn't let in by this check
        drive.files.get("f-1").permissions.clear();
        drive.files.get("f-1").permissions.add(user("p-bob", "bob@kayzen.test"));
        makeStale(gdrive.id());
        assertThat(access.canRead(ref("alice"), doc).reason()).isEqualTo(Reason.REVOKED_AT_SOURCE);
        assertThat(access.visibleDocuments(ref("alice"), null)).isEmpty();
        assertThat(access.describe(tenant.id(), doc).orElseThrow().acl()).containsExactly(
                "i:" + tenant.slug() + ":gdrive:p-bob");

        // bob's Drive account is only known (mapped to bob) once a sync has seen it; the check alone doesn't map anyone
        assertThat(access.canRead(ref("bob"), doc).reason()).isEqualTo(Reason.NOT_IN_ACL);
        drive.changed("f-1");
        connectors.syncNow(gdrive.id());
        assertThat(access.canRead(ref("bob"), doc).reason()).isEqualTo(Reason.GRANTED);

        drive.files.get("f-1").permissionsForbidden = true;
        makeStale(gdrive.id());
        assertThat(access.canRead(ref("bob"), doc).reason()).isEqualTo(Reason.PERMISSIONS_INCOMPLETE);

        drive.files.remove("f-1");
        makeStale(gdrive.id());
        assertThat(access.canRead(ref("bob"), doc).allowed()).isFalse();
        assertThat(access.describe(tenant.id(), doc).orElseThrow().deleted()).isFalse(); // quarantined: no ACL to check
    }

    @Test
    void driveDeletionFoundByTheCheckTombstonesTheDocument() {
        UUID doc = driveFileSharedWithAlice();
        drive.files.get("f-1").trashed = true;
        makeStale(gdrive.id());
        assertThat(access.canRead(ref("alice"), doc).reason()).isEqualTo(Reason.DELETED_AT_SOURCE);
        assertThat(access.describe(tenant.id(), doc).orElseThrow().deleted()).isTrue();
    }

    @Test
    void driveTimeoutAndOutageDeny() {
        UUID doc = driveFileSharedWithAlice();
        drive.delayMillis = 500;
        makeStale(gdrive.id());
        long start = System.nanoTime();
        assertThat(access.canRead(ref("alice"), doc).reason()).isEqualTo(Reason.SOURCE_TIMEOUT);
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(450);

        drive.delayMillis = 0;
        drive.failNext.set(10);
        assertThat(access.canRead(ref("alice"), doc).reason()).isEqualTo(Reason.SOURCE_UNAVAILABLE);
    }

    // --- Slack private channels ----------------------------------------------------------------

    @Test
    void slackChannelMadePrivateStopsWorkspaceAccessToOldThreadsOnTheNextSync() {
        var slack = new FakeSlack();
        slack.install(FakeSources.API);
        slack.user("U1", "ana@kayzen.test");
        slack.user("U2", "raj@kayzen.test");
        // a thread far outside the re-read window: the sync will never fetch it again
        long old = Instant.now().minusSeconds(60L * 24 * 3600).getEpochSecond();
        slack.channel("C7", "plans", false, "U1").messages.add(message(old + ".000100", "U1", "old plan"));
        var c = connectors.create(new CreateConnector(tenant.slug(), "slack", "Slack",
                Map.of("authMode", "token", "includePrivateChannels", true, "historyDays", 90),
                Map.of("botToken", "xoxb-test-token", "signingSecret", "x"), true, null));
        connectors.syncNow(c.id());
        UUID thread = docId("slack", "C7/" + old + ".000100");
        assertThat(access.canRead(ref("raj"), thread).allowed()).isTrue();    // public: whole workspace

        slack.channels.get("C7").isPrivate = true;                             // raj isn't a member
        connectors.syncNow(c.id());
        assertThat(access.canRead(ref("raj"), thread).reason()).isEqualTo(Reason.NOT_IN_ACL);
        assertThat(access.visibleDocuments(ref("raj"), null)).isEmpty();
        assertThat(access.canRead(ref("ana"), thread).allowed()).isTrue();
    }

    @Test
    void privateChannelMembersOnlyAndRemovalPropagatesThroughTheCache() {
        var slack = new FakeSlack();
        slack.install(FakeSources.API);
        slack.user("U1", "ana@kayzen.test");
        slack.user("U2", "raj@kayzen.test");
        long ts = Instant.now().minusSeconds(3600).getEpochSecond();
        slack.channel("G1", "exec", true, "U1").messages.add(message(ts + ".000100", "U1", "Board numbers"));
        slack.channel("C1", "general", false, "U1", "U2").messages.add(message(ts + ".000200", "U2", "hi"));
        var c = connectors.create(new CreateConnector(tenant.slug(), "slack", "Slack",
                Map.of("authMode", "token", "includePrivateChannels", true),
                Map.of("botToken", "xoxb-test-token", "signingSecret", "x"), true, null));
        connectors.syncNow(c.id());
        UUID secret = docId("slack", "G1/" + ts + ".000100");
        UUID general = docId("slack", "C1/" + ts + ".000200");

        assertThat(access.describe(tenant.id(), secret).orElseThrow().acl())
                .containsExactly("s:" + tenant.slug() + ":slack:G1");       // never the workspace
        assertThat(access.canRead(ref("ana"), secret).allowed()).isTrue();  // principals now cached
        assertThat(access.canRead(ref("raj"), secret).reason()).isEqualTo(Reason.NOT_IN_ACL);
        assertThat(access.canRead(ref("raj"), general).allowed()).isTrue();

        // ana leaves the private channel: the next sync updates membership and drops her cached principals
        slack.channels.get("G1").members.remove("U1");
        connectors.syncNow(c.id());
        assertThat(principals.principalsOf(ref("ana")).principals()).doesNotContain("s:" + tenant.slug() + ":slack:G1");
        assertThat(access.canRead(ref("ana"), secret).reason()).isEqualTo(Reason.NOT_IN_ACL);
        assertThat(access.visibleDocuments(ref("ana"), null)).extracting(d -> d.id()).containsExactly(general);

        // the bot is removed from the channel and the stored state is old: the check says it's gone
        slack.channels.get("G1").members.add("U1");
        connectors.syncNow(c.id());
        assertThat(access.canRead(ref("ana"), secret).allowed()).isTrue();
        slack.channels.get("G1").botIsMember = false;
        makeStale(c.id());
        assertThat(access.canRead(ref("ana"), secret).reason()).isEqualTo(Reason.DELETED_AT_SOURCE);
    }
}
