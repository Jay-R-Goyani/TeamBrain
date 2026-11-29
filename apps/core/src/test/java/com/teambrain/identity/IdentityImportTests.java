package com.teambrain.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.IntegrationTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class IdentityImportTests {

    @Autowired
    IdentityImport identityImport;

    @Autowired
    JdbcClient jdbc;

    static IdentitySnapshot.User user(String email) {
        UUID id = UUID.nameUUIDFromBytes(email.getBytes());
        return new IdentitySnapshot.User(id, email, email, id.toString(), Map.of());
    }

    static IdentitySnapshot snapshot(String suffix, List<IdentitySnapshot.Membership> memberships) {
        return new IdentitySnapshot(
                List.of(user("a" + suffix + "@kayzen.tech"), user("b" + suffix + "@kayzen.tech")),
                List.of(new IdentitySnapshot.Group(UUID.nameUUIDFromBytes(("eng" + suffix).getBytes()), "eng", "Eng",
                                null, null),
                        new IdentitySnapshot.Group(UUID.nameUUIDFromBytes(("pay" + suffix).getBytes()), "eng-payments",
                                "Payments", "eng", null)),
                memberships);
    }

    @Test
    void importIsIdempotentAndBuildsTheGroupTree() {
        String slug = "imp-" + UUID.randomUUID().toString().substring(0, 6);
        var s = snapshot(slug, List.of(IdentitySnapshot.Membership.user("eng-payments", "a" + slug + "@kayzen.tech")));

        var first = identityImport.importSnapshot(slug, "Imp", s);
        var second = identityImport.importSnapshot(slug, "Imp", s);

        assertThat(first.membershipsAdded()).isEqualTo(1);
        assertThat(second.membershipsAdded()).isZero();
        assertThat(second.tenant().id()).isEqualTo(first.tenant().id());
        UUID t = first.tenant().id();
        assertThat(count("SELECT count(*) FROM app_user WHERE tenant_id = ?", t)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM user_group WHERE tenant_id = ?", t)).isEqualTo(2);
        assertThat(jdbc.sql("""
                SELECT p.group_key FROM user_group c JOIN user_group p ON p.id = c.parent_group_id
                WHERE c.tenant_id = ? AND c.group_key = 'eng-payments'
                """).param(t).query(String.class).single()).isEqualTo("eng");
    }

    @Test
    void membershipsNoLongerInTheSnapshotAreRemoved() {
        String slug = "imp-" + UUID.randomUUID().toString().substring(0, 6);
        String a = "a" + slug + "@kayzen.tech";
        String b = "b" + slug + "@kayzen.tech";
        identityImport.importSnapshot(slug, "Imp", snapshot(slug, List.of(
                IdentitySnapshot.Membership.user("eng", a), IdentitySnapshot.Membership.user("eng", b),
                IdentitySnapshot.Membership.group("eng", "eng-payments"))));

        var result = identityImport.importSnapshot(slug, "Imp", snapshot(slug, List.of(
                IdentitySnapshot.Membership.user("eng", a))));

        assertThat(result.membershipsRemoved()).isEqualTo(2);
        assertThat(result.memberships()).isEqualTo(1);
    }

    @Test
    void unknownMemberFailsTheWholeImport() {
        String slug = "imp-" + UUID.randomUUID().toString().substring(0, 6);
        assertThatThrownBy(() -> identityImport.importSnapshot(slug, "Imp", snapshot(slug,
                List.of(IdentitySnapshot.Membership.user("eng", "ghost@kayzen.tech")))))
                .isInstanceOf(IllegalArgumentException.class);
        // transactional: nothing from the failed import is left behind
        assertThat(count("SELECT count(*) FROM tenant WHERE slug = ?", slug)).isZero();
    }

    @Test
    void userIdOwnedByAnotherTenantIsRefused() {
        String slugA = "imp-" + UUID.randomUUID().toString().substring(0, 6);
        String slugB = "imp-" + UUID.randomUUID().toString().substring(0, 6);
        var s = snapshot(slugA, List.of());
        identityImport.importSnapshot(slugA, "A", s);
        assertThatThrownBy(() -> identityImport.importSnapshot(slugB, "B", s))
                .hasMessageContaining("another tenant");
    }

    long count(String sql, Object arg) {
        return jdbc.sql(sql).param(arg).query(Long.class).single();
    }
}
