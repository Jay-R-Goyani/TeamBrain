package com.teambrain.connectors;

import static com.teambrain.connectors.fakes.FakeDrive.group;
import static com.teambrain.connectors.fakes.FakeDrive.member;
import static com.teambrain.connectors.fakes.FakeDrive.memberGroup;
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
import com.teambrain.permissions.UserRef;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Files shared with a Google Group reach the group's members, nested groups included, once the
 * connector may read the Admin Directory (opt-in: syncGroupMembers). Without it, or when Google
 * refuses, group shares keep granting nobody.
 */
@IntegrationTest
@Import({ConnectorTestSupport.class, FakeSources.class})
class DriveGroupMembershipTests {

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

    FakeDrive drive;
    Tenant tenant;
    Map<String, UUID> users;

    @BeforeEach
    void setUp() {
        FakeSources.API.reset();
        drive = new FakeDrive();
        drive.install(FakeSources.API);
        tenant = ConnectorTestSupport.newTenant(tenants);
        users = Map.of("alice", UUID.randomUUID(), "bob", UUID.randomUUID(), "carol", UUID.randomUUID());
        identityImport.importSnapshot(tenant.slug(), tenant.name(), new IdentitySnapshot(users.entrySet().stream()
                .map(e -> new IdentitySnapshot.User(e.getValue(), e.getKey() + "@kayzen.test", e.getKey(), null, Map.of()))
                .toList(), List.of(), List.of()));

        var plan = drive.file("f-plan", "Engineering plan");
        plan.content = "the plan";
        plan.permissions.add(group("g-eng", "eng@kayzen.test"));
        drive.groups.put("g-eng", "eng@kayzen.test");
        drive.groups.put("g-platform", "platform@kayzen.test");
        drive.groupMembers.put("g-eng", new ArrayList<>(List.of(member("p-alice", "alice@kayzen.test"),
                memberGroup("g-platform"))));
        drive.groupMembers.put("g-platform", new ArrayList<>(List.of(member("p-bob", "bob@kayzen.test"))));
    }

    ConnectorView connect(boolean syncGroupMembers) {
        var c = connectors.create(new CreateConnector(tenant.slug(), "gdrive", "Drive", Map.of("clientId", "client-1",
                "syncGroupMembers", syncGroupMembers), Map.of("clientSecret", "s"), true, null));
        connectors.completeAuthorization(ConnectorFixtures.state(connectors.authorizationUrl(c.id())), "good-code");
        return c;
    }

    boolean canRead(String user) {
        UUID doc = jdbc.sql("SELECT id FROM document WHERE tenant_id = ? AND external_id = 'f-plan'").param(tenant.id())
                .query(UUID.class).single();
        return access.canRead(new UserRef(tenant.id(), users.get(user)), doc).allowed();
    }

    @Test
    void groupSharesReachMembersAndNestedGroupsMembers() {
        var c = connect(true);
        assertThat(connectors.authorizationUrl(c.id())).contains("admin.directory.group.readonly");
        assertThat(connectors.syncNow(c.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);

        assertThat(canRead("alice")).isTrue();
        assertThat(canRead("bob")).isTrue();   // through g-platform inside g-eng
        assertThat(canRead("carol")).isFalse();
    }

    @Test
    void removedMembersLoseAccessAtTheNextReadOfTheDirectory() {
        var c = connect(true);
        connectors.syncNow(c.id());
        assertThat(canRead("bob")).isTrue();

        drive.groupMembers.get("g-platform").clear();
        assertThat(connectors.syncNow(c.id(), true).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(canRead("bob")).isFalse();
        assertThat(canRead("alice")).isTrue();
    }

    @Test
    void withoutTheOptionOrTheDirectoryScopeGroupSharesGrantNobody() {
        var off = connect(false);
        assertThat(connectors.authorizationUrl(off.id())).doesNotContain("admin.directory");
        connectors.syncNow(off.id());
        assertThat(canRead("alice")).isFalse();
        assertThat(FakeSources.API.calls("GET", "/google/admin/directory/v1/groups")).isEmpty();
    }

    @Test
    void aRefusedDirectoryDoesNotFailTheSync() {
        drive.directoryForbidden = true;
        var c = connect(true);
        assertThat(connectors.syncNow(c.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(canRead("alice")).isFalse();
        assertThat(jdbc.sql("SELECT count(*) FROM document WHERE tenant_id = ? AND external_id = 'f-plan'")
                .param(tenant.id()).query(Integer.class).single()).isEqualTo(1);
    }
}
