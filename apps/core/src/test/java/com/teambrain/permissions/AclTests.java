package com.teambrain.permissions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class AclTests {

    @Test
    void principalsRoundTrip() {
        assertThat(Principal.parse("t:kayzen:all")).isEqualTo(Principal.allOf("kayzen"));
        assertThat(Principal.parse("g:kayzen:eng-payments")).isEqualTo(Principal.group("kayzen", "eng-payments"));
        assertThat(Principal.user("kayzen", "Priya@Kayzen.tech").toString()).isEqualTo("u:kayzen:priya@kayzen.tech");
    }

    @Test
    void malformedPrincipalsAreRejected() {
        for (String bad : List.of("kayzen", "x:kayzen:all", "t:kayzen:everyone", "g:kayzen:Bad Key", "u:kayzen:not-an-email",
                "u:kayzen:Upper@kayzen.tech", "t:A:all")) {
            assertThatThrownBy(() -> Principal.parse(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void aclIsSortedAndDeduplicated() {
        var acl = new Acl(List.of("g:kayzen:hr", "t:kayzen:all", "g:kayzen:hr"));
        assertThat(acl.principals()).containsExactly("g:kayzen:hr", "t:kayzen:all");
        assertThat(acl).isEqualTo(new Acl(List.of("t:kayzen:all", "g:kayzen:hr")));
    }

    @Test
    void emptyAclMeansNobody() {
        assertThat(Acl.nobody().isEmpty()).isTrue();
    }

    @Test
    void requireTenantRejectsForeignPrincipals() {
        assertThat(Acl.tenantWide("kayzen").requireTenant("kayzen")).isNotNull();
        assertThatThrownBy(() -> new Acl(List.of("g:other:hr")).requireTenant("kayzen"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
