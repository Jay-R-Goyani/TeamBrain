package com.teambrain.connectors;

import static com.teambrain.connectors.fakes.ConnectorFixtures.doc;
import static com.teambrain.connectors.fakes.ConnectorFixtures.live;
import static com.teambrain.connectors.fakes.FakeDrive.anyone;
import static com.teambrain.connectors.fakes.FakeDrive.domain;
import static com.teambrain.connectors.fakes.FakeDrive.group;
import static com.teambrain.connectors.fakes.FakeDrive.user;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport.EventLog;
import com.teambrain.connectors.fakes.ConnectorFixtures;
import com.teambrain.connectors.fakes.FakeDrive;
import com.teambrain.connectors.fakes.FakeSources;
import com.teambrain.documents.DocumentChanged.ChangeType;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
@Import({ConnectorTestSupport.class, FakeSources.class})
class GoogleDriveConnectorTests {

    @Autowired
    ConnectorService connectors;

    @Autowired
    Tenants tenants;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventLog events;

    FakeDrive drive;
    Tenant tenant;
    ConnectorView connector;

    @BeforeEach
    void setUp() {
        FakeSources.API.reset();
        drive = new FakeDrive();
        drive.install(FakeSources.API);
        tenant = ConnectorTestSupport.newTenant(tenants);
        connector = connectors.create(new CreateConnector(tenant.slug(), "gdrive", "Drive",
                Map.of("clientId", "client-1", "tenantDomains", List.of("kayzen.test"), "pageSize", 2,
                        "maxFileBytes", 50),
                Map.of("clientSecret", "client-secret-value"), true, null));
    }

    void authorize() {
        String url = connectors.authorizationUrl(connector.id());
        connectors.completeAuthorization(ConnectorFixtures.state(url), "good-code");
    }

    Map<String, Object> row(String id) {
        return doc(jdbc, tenant.id(), "gdrive", id);
    }

    void standardFiles() {
        var shared = drive.file("f-shared", "Team plan");
        shared.content = "plan text";
        shared.permissions.addAll(List.of(user("u-alice", "alice@kayzen.test"), group("g-eng", "eng@kayzen.test")));
        var company = drive.file("f-company", "Handbook");
        company.content = "for everyone";
        company.permissions.add(domain("kayzen.test", true));
        var link = drive.file("f-link", "Link only");
        link.content = "secret-ish";
        link.permissions.addAll(List.of(user("u-bob", "bob@kayzen.test"), anyone(false), domain("other.test", true)));
        var hidden = drive.file("f-hidden", "Can't see sharing");
        hidden.content = "x";
        hidden.permissionsForbidden = true;
        var image = drive.file("f-image", "photo.png");
        image.mimeType = "image/png";
        image.permissions.add(user("u-alice", "alice@kayzen.test"));
    }

    @Test
    void oauthUsesReadOnlyScopeOfflineAccessAndSingleUseState() {
        String url = connectors.authorizationUrl(connector.id());
        assertThat(url).contains("scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fdrive.readonly")
                .contains("access_type=offline").contains("redirect_uri=").doesNotContain("client-secret-value");
        assertThat(connectors.get(connector.id()).authState()).isEqualTo("pending");
        assertThatThrownBy(() -> connectors.syncNow(connector.id())).isInstanceOf(ConnectorErrors.Conflict.class)
                .hasMessageContaining("authorized");

        String state = ConnectorFixtures.state(url);
        connectors.completeAuthorization(state, "good-code");
        assertThat(connectors.get(connector.id()).authState()).isEqualTo("authorized");
        assertThatThrownBy(() -> connectors.completeAuthorization(state, "good-code"))
                .isInstanceOf(ConnectorErrors.Invalid.class);
        // tokens are stored encrypted and never listed
        assertThat(connectors.get(connector.id()).secretNames()).containsExactly("clientSecret");
        byte[] stored = jdbc.sql("SELECT ciphertext FROM connector_secret WHERE connector_id = ? AND name = 'oauth.access_token'")
                .param(connector.id()).query(byte[].class).single();
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain(drive.accessToken);
    }

    @Test
    void firstSyncMapsEverySharingShapeAndQuarantinesUnknownPermissions() {
        standardFiles();
        authorize();

        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().pages()).isGreaterThanOrEqualTo(3); // 5 files, 2 per page
        String t = tenant.slug();
        assertThat(row("f-shared").get("acl")).isEqualTo("[\"i:" + t + ":gdrive:u-alice\", \"s:" + t + ":gdrive:g-eng\"]");
        assertThat(row("f-company").get("acl")).isEqualTo("[\"t:" + t + ":all\"]");
        // link-only and other-domain sharing never become tenant-wide
        assertThat((String) row("f-link").get("acl")).doesNotContain(":all\"")
                .contains("i:" + t + ":gdrive:u-bob").contains("s:" + t + ":gdrive:anyone-with-link");
        var hidden = row("f-hidden");
        assertThat(hidden.get("acl")).isEqualTo("[]");
        assertThat(hidden.get("permission_state")).isEqualTo("incomplete");
        assertThat(result.stats().quarantined()).isEqualTo(1);
        assertThat((String) row("f-image").get("metadata")).contains("\"contentStatus\": \"unsupported_type\"");
        assertThat((String) row("f-shared").get("metadata")).contains("\"contentStatus\": \"exported\"");
    }

    @Test
    void sourceIdentitiesAreStoredAndMappedByVerifiedEmail() {
        standardFiles();
        jdbc.sql("INSERT INTO app_user (tenant_id, email, display_name) VALUES (?, 'alice@kayzen.test', 'Alice')")
                .param(tenant.id()).update();
        authorize();
        connectors.syncNow(connector.id());

        var alice = jdbc.sql("""
                SELECT si.email, si.mapping_method, u.email AS mapped
                FROM source_identity si LEFT JOIN app_user u ON u.id = si.user_id
                WHERE si.tenant_id = ? AND si.source = 'gdrive' AND si.source_id = 'u-alice'""")
                .param(tenant.id()).query().singleRow();
        assertThat(alice.get("mapping_method")).isEqualTo("verified_email");
        assertThat(alice.get("mapped")).isEqualTo("alice@kayzen.test");
        long bobMapped = jdbc.sql("SELECT count(*) FROM source_identity WHERE tenant_id = ? AND source_id = 'u-bob' AND user_id IS NOT NULL")
                .param(tenant.id()).query(Long.class).single();
        assertThat(bobMapped).isZero();
    }

    @Test
    void incrementalChangesUpdatesRevocationsAndDeletions() {
        standardFiles();
        authorize();
        connectors.syncNow(connector.id());
        assertThat(connectors.syncNow(connector.id()).stats().changed()).isZero();

        var shared = drive.files.get("f-shared");
        shared.version = 2;
        shared.content = "plan text v2";
        drive.changed("f-shared");
        var company = drive.files.get("f-company");
        company.version = 2;
        company.permissions.clear();
        company.permissions.add(user("u-carol", "carol@kayzen.test"));
        drive.changed("f-company");
        drive.files.get("f-link").trashed = true;
        drive.files.get("f-link").version = 3;
        drive.changed("f-link");
        drive.removed("f-image");

        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().updated()).isEqualTo(2);
        assertThat(result.stats().deleted()).isEqualTo(2);
        assertThat(row("f-company").get("acl")).isEqualTo("[\"i:" + tenant.slug() + ":gdrive:u-carol\"]");
        assertThat(row("f-link").get("deleted")).isEqualTo(true);
        assertThat(row("f-image").get("deleted")).isEqualTo(true);
        assertThat(events.forTenant(tenant.id())).filteredOn(e -> e.change() == ChangeType.DELETED).hasSize(2);
    }

    @Test
    void permissionsBecomingReadableReleasesQuarantine() {
        standardFiles();
        authorize();
        connectors.syncNow(connector.id());
        var hidden = drive.files.get("f-hidden");
        hidden.permissionsForbidden = false;
        hidden.permissions.add(user("u-alice", "alice@kayzen.test"));
        hidden.version = 2;
        drive.changed("f-hidden");

        connectors.syncNow(connector.id());

        assertThat(row("f-hidden").get("permission_state")).isEqualTo("complete");
        assertThat(row("f-hidden").get("acl")).isEqualTo("[\"i:" + tenant.slug() + ":gdrive:u-alice\"]");
    }

    @Test
    void rateLimitsAndQuotaErrorsAreRetried() {
        standardFiles();
        authorize();
        drive.rateLimitNext.set(1);
        drive.quotaNext.set(1);

        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().rateLimited()).isEqualTo(2);
        assertThat(live(jdbc, tenant.id(), "gdrive")).isEqualTo(5);
    }

    @Test
    void expiredAccessTokenIsRefreshedAndRevokedRefreshNeedsReauthorization() {
        standardFiles();
        drive.expiresIn = 30; // inside the 60s skew: every call refreshes
        authorize();
        String first = drive.accessToken;

        assertThat(connectors.syncNow(connector.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(drive.accessToken).isNotEqualTo(first);

        drive.refreshRevoked = true;
        drive.changed("f-shared");
        var failed = connectors.syncNow(connector.id());
        assertThat(failed.status()).isEqualTo(SyncResult.Status.FAILED);
        assertThat(failed.error()).doesNotContain(drive.refreshToken).doesNotContain("client-secret-value");
        assertThat(connectors.get(connector.id()).authState()).isEqualTo("reauthorization_required");

        drive.refreshRevoked = false;
        authorize();
        assertThat(connectors.syncNow(connector.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
    }

    @Test
    void failedPageResumesFromSavedCursor() {
        for (int i = 0; i < 6; i++) {
            drive.file("f" + i, "File " + i).permissions.add(user("u-alice", "alice@kayzen.test"));
        }
        authorize();
        // first page works; every later listing fails, past the retries
        drive.listingsBeforeOutage.set(1);
        var failed = connectors.syncNow(connector.id());
        assertThat(failed.status()).isEqualTo(SyncResult.Status.FAILED);
        long afterFailure = live(jdbc, tenant.id(), "gdrive");
        assertThat(afterFailure).isEqualTo(2);

        drive.listingsBeforeOutage.set(-1);
        FakeSources.API.requests.clear();
        var resumed = connectors.syncNow(connector.id());
        assertThat(resumed.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        var listCalls = FakeSources.API.calls("GET", "/google/drive/v3/files").stream()
                .filter(r -> r.path().equals("/google/drive/v3/files")).toList();
        assertThat(listCalls.getFirst().q("pageToken")).isEqualTo("2");
        assertThat(live(jdbc, tenant.id(), "gdrive")).isEqualTo(6);
    }

    @Test
    void invalidChangeTokenFallsBackToAFullListing() {
        standardFiles();
        authorize();
        connectors.syncNow(connector.id());
        jdbc.sql("UPDATE sync_cursor SET cursor = '{\"phase\":\"changes\",\"changeToken\":\"expired\"}' WHERE connector_id = ?")
                .param(connector.id()).update();

        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().changed()).isZero();
    }

    @Test
    void aFileWithMalformedMetadataIsSkippedWithoutStoppingTheSync() {
        standardFiles();
        authorize();
        connectors.syncNow(connector.id());
        var plan = drive.files.get("f-shared");
        plan.version = 2;
        plan.modifiedTime = "yesterday-ish";
        var odd = drive.file("f-odd", "Odd one");
        odd.content = "odd";
        odd.modifiedTime = "not a date";
        odd.permissions.add(domain("kayzen.test", true));
        var fine = drive.file("f-fine", "Fine one");
        fine.content = "fine";
        fine.permissions.add(domain("kayzen.test", true));
        drive.changed("f-shared");
        drive.changed("f-odd");
        drive.changed("f-fine");

        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().rejected()).isEqualTo(2);
        assertThat(result.stats().created()).isEqualTo(1);
        assertThat(row("f-fine").get("deleted")).isEqualTo(false);
        assertThat(live(jdbc, tenant.id(), "gdrive")).isEqualTo(6); // the 5 from before + f-fine

        // still unreadable on the next full pass, but it exists: the stored copy isn't swept
        var reconcile = connectors.syncNow(connector.id(), true);
        assertThat(reconcile.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(reconcile.stats().rejected()).isEqualTo(2);
        assertThat(row("f-shared").get("deleted")).isEqualTo(false);
        assertThat(live(jdbc, tenant.id(), "gdrive")).isEqualTo(6);
    }

    @Test
    void reconcileDeletesFilesThatVanishedWithoutAChange() {
        standardFiles();
        authorize();
        connectors.syncNow(connector.id());
        drive.files.remove("f-company"); // no change entry: incremental can't see it

        assertThat(connectors.syncNow(connector.id()).stats().deleted()).isZero();
        var reconcile = connectors.syncNow(connector.id(), true);

        assertThat(reconcile.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(reconcile.stats().deleted()).isEqualTo(1);
        assertThat(row("f-company").get("deleted")).isEqualTo(true);
        assertThat(live(jdbc, tenant.id(), "gdrive")).isEqualTo(4);
        // a second reconcile finds nothing new
        assertThat(connectors.syncNow(connector.id(), true).stats().changed()).isZero();
    }

    @Test
    void listingAndChangeFeedCoverTheSameFiles() {
        standardFiles();
        authorize();
        connectors.syncNow(connector.id());
        drive.changed("f-shared");
        connectors.syncNow(connector.id());
        var list = FakeSources.API.calls("GET", "/google/drive/v3/files").stream()
                .filter(r -> r.path().equals("/google/drive/v3/files")).findFirst().orElseThrow();
        var changes = FakeSources.API.calls("GET", "/google/drive/v3/changes").stream()
                .filter(r -> r.path().equals("/google/drive/v3/changes")).findFirst().orElseThrow();
        assertThat(list.q("includeItemsFromAllDrives")).isEqualTo("false");
        assertThat(changes.q("includeItemsFromAllDrives")).isEqualTo("false");
    }

    @Test
    void connectionTestReportsTheAccount() {
        authorize();
        var test = connectors.testConnection(connector.id());
        assertThat(test.ok()).isTrue();
        assertThat(test.detail()).contains("svc@kayzen.test");
    }
}
