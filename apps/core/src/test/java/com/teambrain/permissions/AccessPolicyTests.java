package com.teambrain.permissions;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.permissions.AccessDecision.Reason;
import com.teambrain.permissions.EffectivePrincipals.Status;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The decision rules on their own, without a database. */
class AccessPolicyTests {

    static final UUID TENANT = UUID.randomUUID();
    static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");
    static final Duration MAX_AGE = Duration.ofMinutes(10);

    static EffectivePrincipals user(String... principals) {
        return new EffectivePrincipals(TENANT, "acme", UUID.randomUUID(), Status.ACTIVE, List.of(principals), NOW);
    }

    static DocumentFacts doc(String... acl) {
        return new DocumentFacts(UUID.randomUUID(), TENANT, false, true, List.of(acl), NOW.minusSeconds(60));
    }

    static Reason decide(EffectivePrincipals who, DocumentFacts doc) {
        return AccessPolicy.decide(who, doc, NOW, MAX_AGE).reason();
    }

    @Test
    void grantsOnAnyMatchingPrincipal() {
        var who = user("u:acme:a@x.io", "t:acme:all", "g:acme:eng", "s:acme:slack:C1");
        assertThat(decide(who, doc("g:acme:hr", "g:acme:eng"))).isEqualTo(Reason.GRANTED);
        assertThat(decide(who, doc("s:acme:slack:C1"))).isEqualTo(Reason.GRANTED);
        assertThat(decide(who, doc("t:acme:all"))).isEqualTo(Reason.GRANTED);
        assertThat(AccessPolicy.decide(who, doc("u:acme:a@x.io"), NOW, MAX_AGE).allowed()).isTrue();
    }

    @Test
    void deniesWithoutAMatchOrWithAnEmptyAcl() {
        var who = user("u:acme:a@x.io", "t:acme:all");
        assertThat(decide(who, doc("g:acme:hr"))).isEqualTo(Reason.NOT_IN_ACL);
        assertThat(decide(who, doc())).isEqualTo(Reason.NOT_IN_ACL);
        // prefix of a principal isn't a match
        assertThat(decide(user("g:acme:eng"), doc("g:acme:eng-payments"))).isEqualTo(Reason.NOT_IN_ACL);
    }

    @Test
    void inactiveUsersAreDeniedWhateverTheAclSays() {
        var doc = doc("t:acme:all");
        assertThat(decide(EffectivePrincipals.none(new UserRef(TENANT, UUID.randomUUID()), "acme", Status.USER_DISABLED, NOW), doc))
                .isEqualTo(Reason.USER_DISABLED);
        assertThat(decide(EffectivePrincipals.none(new UserRef(TENANT, UUID.randomUUID()), null, Status.UNKNOWN_USER, NOW), doc))
                .isEqualTo(Reason.UNKNOWN_USER);
        assertThat(decide(EffectivePrincipals.none(new UserRef(TENANT, UUID.randomUUID()), "acme", Status.TENANT_SUSPENDED, NOW), doc))
                .isEqualTo(Reason.TENANT_SUSPENDED);
    }

    @Test
    void otherTenantDeletedQuarantinedAndMissingDocumentsAreDenied() {
        var who = user("t:acme:all");
        assertThat(decide(who, new DocumentFacts(UUID.randomUUID(), UUID.randomUUID(), false, true, List.of("t:acme:all"),
                NOW))).isEqualTo(Reason.TENANT_MISMATCH);
        assertThat(decide(who, new DocumentFacts(UUID.randomUUID(), TENANT, true, true, List.of("t:acme:all"), NOW)))
                .isEqualTo(Reason.DELETED);
        assertThat(decide(who, new DocumentFacts(UUID.randomUUID(), TENANT, false, false, List.of(), NOW)))
                .isEqualTo(Reason.PERMISSIONS_INCOMPLETE);
        assertThat(decide(who, null)).isEqualTo(Reason.NOT_FOUND);
    }

    @Test
    void oneForeignOrMalformedEntryInvalidatesTheWholeAcl() {
        var who = user("t:acme:all");
        assertThat(decide(who, doc("t:acme:all", "t:globex:all"))).isEqualTo(Reason.INVALID_ACL);
        assertThat(decide(who, doc("t:acme:all", "garbage"))).isEqualTo(Reason.INVALID_ACL);
    }

    @Test
    void stalePermissionsNeedTheSource() {
        var who = user("t:acme:all");
        var old = new DocumentFacts(UUID.randomUUID(), TENANT, false, true, List.of("t:acme:all"), NOW.minus(Duration.ofMinutes(11)));
        var never = new DocumentFacts(UUID.randomUUID(), TENANT, false, true, List.of("t:acme:all"), null);
        assertThat(AccessPolicy.decide(who, old, NOW, MAX_AGE)).isEqualTo(AccessDecision.deny(Reason.STALE));
        assertThat(decide(who, never)).isEqualTo(Reason.STALE);
        // stale doesn't hide a plain "no": that's reported first
        assertThat(decide(user("g:acme:x"), old)).isEqualTo(Reason.NOT_IN_ACL);
    }

    @Test
    void sourceAnswerCanOnlyNarrow() {
        var who = user("u:acme:a@x.io", "t:acme:all");
        assertThat(AccessPolicy.afterSourceCheck(who, true, true, new Acl(List.of("t:acme:all"))).reason())
                .isEqualTo(Reason.GRANTED_AFTER_SOURCE_CHECK);
        assertThat(AccessPolicy.afterSourceCheck(who, true, true, new Acl(List.of("g:acme:hr"))).reason())
                .isEqualTo(Reason.REVOKED_AT_SOURCE);
        assertThat(AccessPolicy.afterSourceCheck(who, false, true, Acl.nobody()).reason())
                .isEqualTo(Reason.DELETED_AT_SOURCE);
        assertThat(AccessPolicy.afterSourceCheck(who, true, false, Acl.nobody()).reason())
                .isEqualTo(Reason.PERMISSIONS_INCOMPLETE);
        assertThat(AccessPolicy.afterSourceCheck(who, true, true, new Acl(List.of("t:globex:all"))).reason())
                .isEqualTo(Reason.INVALID_ACL);
    }

    @Test
    void effectivePrincipalsAreSortedImmutableAndEmptyWhenInactive() {
        var p = new EffectivePrincipals(TENANT, "acme", UUID.randomUUID(), Status.ACTIVE,
                List.of("u:acme:a@x.io", "g:acme:b", "g:acme:b", "t:acme:all"), NOW);
        assertThat(p.principals()).containsExactly("g:acme:b", "t:acme:all", "u:acme:a@x.io");
        assertThat(p.groups()).containsExactly("g:acme:b");
        var disabled = new EffectivePrincipals(TENANT, "acme", UUID.randomUUID(), Status.USER_DISABLED,
                List.of("t:acme:all"), NOW);
        assertThat(disabled.principals()).isEmpty();
        assertThat(disabled.matchesAny(List.of("t:acme:all"))).isFalse();
    }
}
