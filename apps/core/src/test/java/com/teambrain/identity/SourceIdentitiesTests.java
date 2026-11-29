package com.teambrain.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.IntegrationTest;
import com.teambrain.identity.SourceIdentityBatch.GroupMembers;
import com.teambrain.identity.SourceIdentityBatch.Member;
import com.teambrain.identity.SourceIdentityBatch.User;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class SourceIdentitiesTests {

    @Autowired
    SourceIdentities identities;

    @Autowired
    Tenants tenants;

    @Autowired
    JdbcClient jdbc;

    Tenant tenant;
    UUID priya;

    @BeforeEach
    void setUp() {
        tenant = tenants.upsert("si-" + UUID.randomUUID().toString().substring(0, 8), "T");
        priya = jdbc.sql("INSERT INTO app_user (tenant_id, email, display_name) VALUES (?, 'priya@kayzen.tech', 'Priya') RETURNING id")
                .param(tenant.id()).query(UUID.class).single();
    }

    static User user(String id, String email, boolean verified) {
        return new User(id, email, verified, id, true, Map.of());
    }

    void apply(User... users) {
        identities.apply(tenant.id(), "slack", new SourceIdentityBatch(List.of(users), List.of(), List.of()), null);
    }

    UUID mappedUser(String sourceId) {
        return jdbc.sql("SELECT user_id FROM source_identity WHERE tenant_id = ? AND source = 'slack' AND source_id = ?")
                .params(tenant.id(), sourceId).query(UUID.class).optional().orElse(null);
    }

    UUID identityId(String sourceId) {
        return jdbc.sql("SELECT id FROM source_identity WHERE tenant_id = ? AND source = 'slack' AND source_id = ?")
                .params(tenant.id(), sourceId).query(UUID.class).single();
    }

    @Test
    void verifiedEmailMapsUnverifiedDoesNot() {
        apply(user("U1", "Priya@kayzen.tech", true), user("U2", "priya@kayzen.tech", false));
        assertThat(mappedUser("U1")).isEqualTo(priya);
        assertThat(mappedUser("U2")).isNull();
    }

    @Test
    void unverifiedEmailAloneNeverMaps() {
        apply(user("U5", "priya@kayzen.tech", false));
        assertThat(mappedUser("U5")).isNull();
    }

    @Test
    void namesNeverMap() {
        apply(new User("U9", null, false, "Priya", true, Map.of()));
        assertThat(mappedUser("U9")).isNull();
    }

    @Test
    void twoAccountsWithTheSameVerifiedEmailAreBothLeftForAnAdmin() {
        apply(user("U1", "priya@kayzen.tech", true));
        assertThat(mappedUser("U1")).isEqualTo(priya);
        apply(user("U2", "priya@kayzen.tech", true));
        assertThat(mappedUser("U1")).isNull();
        assertThat(mappedUser("U2")).isNull();
    }

    @Test
    void emailChangeRemovesAnAutomaticMapping() {
        apply(user("U1", "priya@kayzen.tech", true));
        apply(user("U1", "someone.else@kayzen.tech", true));
        assertThat(mappedUser("U1")).isNull();
    }

    @Test
    void exactSourceIdBeatsEmail() {
        UUID other = jdbc.sql("""
                INSERT INTO app_user (tenant_id, email, display_name, attributes)
                VALUES (?, 'raj@kayzen.tech', 'Raj', '{"source_ids": {"slack": "U7"}}') RETURNING id""")
                .param(tenant.id()).query(UUID.class).single();
        apply(user("U7", "priya@kayzen.tech", true));
        assertThat(mappedUser("U7")).isEqualTo(other);
    }

    @Test
    void manualMappingSurvivesResyncAndCanBeUnlocked() {
        apply(user("U1", "nobody@kayzen.tech", true));
        identities.setMapping(identityId("U1"), priya);
        apply(user("U1", "nobody@kayzen.tech", true));
        assertThat(mappedUser("U1")).isEqualTo(priya);

        identities.unlock(identityId("U1"));
        assertThat(mappedUser("U1")).isNull();
    }

    @Test
    void manualMappingCantStealAnotherLockedMapping() {
        apply(user("U1", "x@kayzen.tech", true), user("U2", "y@kayzen.tech", true));
        identities.setMapping(identityId("U1"), priya);
        assertThatThrownBy(() -> identities.setMapping(identityId("U2"), priya))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unmap it first");
    }

    @Test
    void nestedGroupsResolveAndUnknownGroupsResolveToNothing() {
        identities.apply(tenant.id(), "slack", new SourceIdentityBatch(
                List.of(user("U1", null, false), user("U2", null, false), new User("U3", null, false, "x", false, Map.of())),
                List.of(),
                List.of(new GroupMembers("outer", List.of(Member.user("U1"), Member.group("inner"))),
                        new GroupMembers("inner", List.of(Member.user("U2"), Member.user("U3"))))), null);

        assertThat(identities.userMembers(tenant.id(), "slack", "outer")).contains(Set.of("U1", "U2"));
        assertThat(identities.userMembers(tenant.id(), "slack", "never-synced")).isEmpty();
    }

    @Test
    void memberListsAreReplacedSoRemovalsPropagate() {
        var before = new SourceIdentityBatch(List.of(), List.of(),
                List.of(new GroupMembers("g", List.of(Member.user("U1"), Member.user("U2")))));
        var after = new SourceIdentityBatch(List.of(), List.of(), List.of(new GroupMembers("g", List.of(Member.user("U1")))));
        identities.apply(tenant.id(), "slack", before, null);
        identities.apply(tenant.id(), "slack", after, null);
        long u2 = jdbc.sql("SELECT count(*) FROM source_membership WHERE tenant_id = ? AND member_source_id = 'U2'")
                .param(tenant.id()).query(Long.class).single();
        assertThat(u2).isZero();
    }

    @Test
    void sweepMarksIdentitiesMissingFromAFullPassAsDeleted() {
        UUID run1 = UUID.randomUUID();
        identities.apply(tenant.id(), "slack", new SourceIdentityBatch(List.of(user("U1", null, false),
                user("U2", null, false)), List.of(), List.of(new GroupMembers("g", List.of(Member.user("U2"))))), run1);
        UUID run2 = UUID.randomUUID();
        identities.apply(tenant.id(), "slack", new SourceIdentityBatch(List.of(user("U1", null, false)), List.of(),
                List.of(new GroupMembers("g", List.of()))), run2);

        identities.sweep(tenant.id(), "slack", run2);

        String status = jdbc.sql("SELECT status FROM source_identity WHERE tenant_id = ? AND source_id = 'U2'")
                .param(tenant.id()).query(String.class).single();
        assertThat(status).isEqualTo("deleted");
    }
}
