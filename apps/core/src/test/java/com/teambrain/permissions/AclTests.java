package com.teambrain.permissions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class AclTests {

    @Test
    void principalsRoundTrip() {
        assertThat(Principal.parse("t:acme:all")).isEqualTo(Principal.allOf("acme"));
        assertThat(Principal.parse("g:acme:eng-payments")).isEqualTo(Principal.group("acme", "eng-payments"));
        assertThat(Principal.user("acme", "Priya@Acme.in").toString()).isEqualTo("u:acme:priya@acme.in");
    }

    @Test
    void malformedPrincipalsAreRejected() {
        for (String bad : List.of("acme", "x:acme:all", "t:acme:everyone", "g:acme:Bad Key", "u:acme:not-an-email",
                "u:acme:Upper@acme.in", "t:A:all")) {
            assertThatThrownBy(() -> Principal.parse(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void aclIsSortedAndDeduplicated() {
        var acl = new Acl(List.of("g:acme:hr", "t:acme:all", "g:acme:hr"));
        assertThat(acl.principals()).containsExactly("g:acme:hr", "t:acme:all");
        assertThat(acl).isEqualTo(new Acl(List.of("t:acme:all", "g:acme:hr")));
    }

    @Test
    void emptyAclMeansNobody() {
        assertThat(Acl.nobody().isEmpty()).isTrue();
    }

    @Test
    void requireTenantRejectsForeignPrincipals() {
        assertThat(Acl.tenantWide("acme").requireTenant("acme")).isNotNull();
        assertThatThrownBy(() -> new Acl(List.of("g:other:hr")).requireTenant("acme"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
