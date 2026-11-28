package com.teambrain.permissions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PrincipalTests {

    @Test
    void parsesEveryKind() {
        assertThat(Principal.parse("t:acme:all").kind()).isEqualTo(Principal.Kind.TENANT);
        assertThat(Principal.parse("g:acme:eng-payments").kind()).isEqualTo(Principal.Kind.GROUP);
        assertThat(Principal.parse("u:acme:priya@acme.in").kind()).isEqualTo(Principal.Kind.USER);
        var i = Principal.parse("i:acme:jira:5b10ac8d82e05b22cc7d4ef5");
        assertThat(i.kind()).isEqualTo(Principal.Kind.SOURCE_USER);
        assertThat(i.value()).isEqualTo("jira:5b10ac8d82e05b22cc7d4ef5");
        assertThat(Principal.parse("s:acme:slack:C0123").isGroup()).isTrue();
        assertThat(Principal.parse("i:acme:slack:U1").isGroup()).isFalse();
    }

    @Test
    void normalizeTrimsAndLowerCasesEmailsOnly() {
        assertThat(Principal.normalize("  u:acme:Priya.Shah@ACME.in ")).isEqualTo("u:acme:priya.shah@acme.in");
        // source ids are case-sensitive at the source (Slack, Drive): never folded
        assertThat(Principal.normalize("s:acme:slack:C0ABc")).isEqualTo("s:acme:slack:C0ABc");
        assertThat(Principal.normalize("s:acme:slack:C0ABc")).isNotEqualTo(Principal.normalize("s:acme:slack:c0abc"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "acme", "x:acme:all", "t:acme:everyone", "t:ACME:all", "t:a:all", "g:acme:Eng",
            "g:acme:", "u:acme:not-an-email", "u:acme:a@b:c", "i:acme:noid", "s:acme:Slack:C1", "s:acme:slack:has space",
            "t:acme:all:extra"})
    void rejectsMalformedPrincipals(String bad) {
        assertThat(Principal.isValid(bad)).isFalse();
        assertThatThrownBy(() -> Principal.normalize(bad)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theTenantIsPartOfEveryPrincipal() {
        // same group / email / source id in two tenants are different principals
        assertThat(Principal.group("acme", "eng").toString()).isNotEqualTo(Principal.group("globex", "eng").toString());
        assertThat(Principal.user("acme", "a@x.io").belongsTo("acme")).isTrue();
        assertThat(Principal.user("acme", "a@x.io").belongsTo("globex")).isFalse();
        assertThat(Principal.sourceGroup("acme", "slack", "C1").toString()).isEqualTo("s:acme:slack:C1");
    }

    @Test
    void nullIsNotAPrincipal() {
        assertThat(Principal.isValid(null)).isFalse();
    }

    @Test
    void aclNormalizesAndDeduplicates() {
        var acl = new Acl(List.of("u:acme:A@x.io", "u:acme:a@x.io ", "t:acme:all"));
        assertThat(acl.principals()).containsExactly("t:acme:all", "u:acme:a@x.io");
    }
}
