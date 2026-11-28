package com.teambrain.permissions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.identity.SourceIdentityBatch;
import com.teambrain.identity.SourceIdentityBatch.GroupMembers;
import com.teambrain.identity.SourceIdentityBatch.Member;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** principalsOf / groupsOf against real PostgreSQL: nesting, cycles, removal, tenants. */
class PrincipalResolutionTests extends PermissionTestSupport {

    @Test
    void userGetsTheirOwnPrincipalTheTenantAndDirectGroups() {
        var t = fixtures().tenant("pr");
        t.group("eng").member("eng", "asha").sync();
        var p = principals.principalsOf(t.ref("asha"));
        assertThat(p.active()).isTrue();
        assertThat(p.principals()).containsExactly(t.g("eng"), t.all(), t.u("asha"));
        assertThat(principals.groupsOf(t.ref("asha"))).containsExactly(t.g("eng"));
    }

    @Test
    void groupTreeAndNestedGroupsAreExpandedOverSeveralLevels() {
        var t = fixtures().tenant("pr");
        // tree: company > eng > eng-payments; nested: guild contains eng-payments; all-staff contains guild
        t.group("company").group("eng", "company").group("eng-payments", "eng").group("guild").group("all-staff")
                .subgroup("guild", "eng-payments").subgroup("all-staff", "guild")
                .member("eng-payments", "ravi").group("hr").member("hr", "meera").sync();
        assertThat(principals.groupsOf(t.ref("ravi"))).containsExactlyInAnyOrder(t.g("eng-payments"), t.g("eng"),
                t.g("company"), t.g("guild"), t.g("all-staff"));
        assertThat(principals.groupsOf(t.ref("meera"))).containsExactly(t.g("hr"));
    }

    @Test
    void groupsThatContainEachOtherTerminateAndGiveBothGroups() {
        var t = fixtures().tenant("pr");
        t.group("a").group("b").group("c").subgroup("a", "b").subgroup("b", "c").subgroup("c", "a")
                .member("b", "ivy").sync();
        assertThat(principals.groupsOf(t.ref("ivy"))).containsExactlyInAnyOrder(t.g("a"), t.g("b"), t.g("c"));
    }

    @Test
    void removingAMembershipRemovesTheGroupsReachedThroughIt() {
        var t = fixtures().tenant("pr");
        t.group("eng").group("eng-data", "eng").group("guild").subgroup("guild", "eng-data")
                .member("eng-data", "kai").sync();
        assertThat(principals.groupsOf(t.ref("kai"))).hasSize(3);  // warm the cache too
        t.removeMember("eng-data", "kai").sync();
        assertThat(principals.groupsOf(t.ref("kai"))).isEmpty();
        assertThat(principals.principalsOf(t.ref("kai")).principals()).containsExactly(t.all(), t.u("kai"));
    }

    @Test
    void sameGroupKeysAndEmailsInAnotherTenantStayApart() {
        var a = fixtures().tenant("pa");
        var b = fixtures().tenant("pb");
        a.group("eng").member("eng", "sam").sync();
        b.group("eng").group("secret").member("secret", "sam").sync();
        assertThat(principals.principalsOf(a.ref("sam")).principals())
                .containsExactly(a.g("eng"), a.all(), a.u("sam"))
                .allSatisfy(p -> assertThat(p).contains(":" + a.slug + ":"));
        // a's user looked up under b's tenant id does not exist
        var crossed = principals.principalsOf(new UserRef(b.id, a.ref("sam").userId()));
        assertThat(crossed.status()).isEqualTo(EffectivePrincipals.Status.UNKNOWN_USER);
        assertThat(crossed.principals()).isEmpty();
    }

    @Test
    void unknownAndDisabledUsersHaveNoPrincipals() {
        var t = fixtures().tenant("pr");
        t.group("eng").member("eng", "zed").sync();
        assertThat(principals.principalsOf(new UserRef(t.id, UUID.randomUUID())).status())
                .isEqualTo(EffectivePrincipals.Status.UNKNOWN_USER);
        t.disable("zed");
        var p = principals.principalsOf(t.ref("zed"));
        assertThat(p.status()).isEqualTo(EffectivePrincipals.Status.USER_DISABLED);
        assertThat(p.principals()).isEmpty();
        t.enable("zed");
        assertThat(principals.principalsOf(t.ref("zed")).principals()).contains(t.g("eng"));
    }

    @Test
    void suspendedTenantGivesNothing() {
        var t = fixtures().tenant("pr");
        t.user("ola");
        t.sync();
        jdbc.sql("UPDATE tenant SET status = 'suspended' WHERE id = ?").param(t.id).update();
        principals.invalidateTenant(t.id);
        assertThat(principals.principalsOf(t.ref("ola")).status())
                .isEqualTo(EffectivePrincipals.Status.TENANT_SUSPENDED);
    }

    @Test
    void sourceAccountsAndNestedSourceGroupsAreIncluded() {
        var t = fixtures().tenant("pr");
        t.user("lea");
        t.sync();
        t.source("conf", new SourceIdentityBatch(
                List.of(new SourceIdentityBatch.User("acc-1", t.email("lea"), true, "Lea", true, Map.of())),
                List.of(),
                List.of(new GroupMembers("devs", List.of(Member.user("acc-1"))),
                        new GroupMembers("staff", List.of(Member.group("devs"))),
                        new GroupMembers("loop", List.of(Member.group("staff"))),
                        new GroupMembers("devs", List.of(Member.user("acc-1"), Member.group("loop"))))));
        assertThat(principals.principalsOf(t.ref("lea")).principals()).contains(t.i("conf", "acc-1"),
                t.s("conf", "devs"), t.s("conf", "staff"), t.s("conf", "loop"));
    }

    @Test
    void deletedSourceGroupsAndInactiveAccountsGrantNothing() {
        var t = fixtures().tenant("pr");
        t.user("noa");
        t.sync();
        var run = UUID.randomUUID();
        sourceIdentities.apply(t.id, "slack", new SourceIdentityBatch(
                List.of(new SourceIdentityBatch.User("U1", t.email("noa"), true, "Noa", true, Map.of())),
                List.of(new SourceIdentityBatch.Group("C1", "#one", Map.of()), new SourceIdentityBatch.Group("C2", "#two", Map.of())),
                List.of(new GroupMembers("C1", List.of(Member.user("U1"))), new GroupMembers("C2", List.of(Member.user("U1"))))),
                run);
        assertThat(principals.principalsOf(t.ref("noa")).principals()).contains(t.s("slack", "C1"), t.s("slack", "C2"));

        // reconcile pass that no longer sees C2: it's deleted and grants nothing
        var next = UUID.randomUUID();
        sourceIdentities.apply(t.id, "slack", new SourceIdentityBatch(
                List.of(new SourceIdentityBatch.User("U1", t.email("noa"), true, "Noa", true, Map.of())),
                List.of(new SourceIdentityBatch.Group("C1", "#one", Map.of())),
                List.of(new GroupMembers("C1", List.of(Member.user("U1"))))), next);
        sourceIdentities.sweep(t.id, "slack", next);
        assertThat(principals.principalsOf(t.ref("noa")).principals()).contains(t.s("slack", "C1"))
                .doesNotContain(t.s("slack", "C2"));

        // the Slack account is deactivated: no account principal, no channel memberships
        t.source("slack", new SourceIdentityBatch(
                List.of(new SourceIdentityBatch.User("U1", t.email("noa"), true, "Noa", false, Map.of())), List.of(), List.of()));
        assertThat(principals.principalsOf(t.ref("noa")).principals()).containsExactly(t.all(), t.u("noa"));
    }

    @Test
    void resultIsSortedAndCannotBeModified() {
        var t = fixtures().tenant("pr");
        t.group("b").group("a").member("b", "x").member("a", "x").sync();
        var p = principals.principalsOf(t.ref("x")).principals();
        assertThat(p).isSorted();
        assertThatThrownBy(() -> p.add("t:evil:all"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
