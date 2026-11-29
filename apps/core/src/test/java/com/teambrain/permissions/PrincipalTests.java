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
        assertThat(Principal.parse("t:kayzen:all").kind()).isEqualTo(Principal.Kind.TENANT);
        assertThat(Principal.parse("g:kayzen:eng-payments").kind()).isEqualTo(Principal.Kind.GROUP);
        assertThat(Principal.parse("u:kayzen:priya@kayzen.tech").kind()).isEqualTo(Principal.Kind.USER);
        var i = Principal.parse("i:kayzen:jira:5b10ac8d82e05b22cc7d4ef5");
        assertThat(i.kind()).isEqualTo(Principal.Kind.SOURCE_USER);
        assertThat(i.value()).isEqualTo("jira:5b10ac8d82e05b22cc7d4ef5");
        assertThat(Principal.parse("s:kayzen:slack:C0123").isGroup()).isTrue();
        assertThat(Principal.parse("i:kayzen:slack:U1").isGroup()).isFalse();
    }

    @Test
    void normalizeTrimsAndLowerCasesEmailsOnly() {
        assertThat(Principal.normalize("  u:kayzen:Priya.Shah@KAYZEN.tech ")).isEqualTo("u:kayzen:priya.shah@kayzen.tech");
        // source ids are case-sensitive at the source (Slack, Drive): never folded
        assertThat(Principal.normalize("s:kayzen:slack:C0ABc")).isEqualTo("s:kayzen:slack:C0ABc");
        assertThat(Principal.normalize("s:kayzen:slack:C0ABc")).isNotEqualTo(Principal.normalize("s:kayzen:slack:c0abc"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "kayzen", "x:kayzen:all", "t:kayzen:everyone", "t:KAYZEN:all", "t:a:all", "g:kayzen:Eng",
            "g:kayzen:", "u:kayzen:not-an-email", "u:kayzen:a@b:c", "i:kayzen:noid", "s:kayzen:Slack:C1", "s:kayzen:slack:has space",
            "t:kayzen:all:extra"})
    void rejectsMalformedPrincipals(String bad) {
        assertThat(Principal.isValid(bad)).isFalse();
        assertThatThrownBy(() -> Principal.normalize(bad)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theTenantIsPartOfEveryPrincipal() {
        // same group / email / source id in two tenants are different principals
        assertThat(Principal.group("kayzen", "eng").toString()).isNotEqualTo(Principal.group("globex", "eng").toString());
        assertThat(Principal.user("kayzen", "a@x.io").belongsTo("kayzen")).isTrue();
        assertThat(Principal.user("kayzen", "a@x.io").belongsTo("globex")).isFalse();
        assertThat(Principal.sourceGroup("kayzen", "slack", "C1").toString()).isEqualTo("s:kayzen:slack:C1");
    }

    @Test
    void nullIsNotAPrincipal() {
        assertThat(Principal.isValid(null)).isFalse();
    }

    @Test
    void aclNormalizesAndDeduplicates() {
        var acl = new Acl(List.of("u:kayzen:A@x.io", "u:kayzen:a@x.io ", "t:kayzen:all"));
        assertThat(acl.principals()).containsExactly("t:kayzen:all", "u:kayzen:a@x.io");
    }
}
