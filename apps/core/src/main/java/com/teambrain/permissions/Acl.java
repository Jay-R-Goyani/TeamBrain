package com.teambrain.permissions;

import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

/**
 * Who may read a piece of content: a set of principals. Anyone matching at least one
 * principal can read it; an empty ACL means nobody can.
 *
 * <p>Principals are kept sorted and de-duplicated so two ACLs with the same readers are
 * equal regardless of the order a source returned them in.
 */
public record Acl(List<String> principals) {

    public Acl {
        var sorted = new TreeSet<String>();
        for (String p : principals) {
            sorted.add(Principal.parse(p).toString());
        }
        principals = List.copyOf(sorted);
    }

    public static Acl of(Collection<Principal> principals) {
        return new Acl(principals.stream().map(Principal::toString).toList());
    }

    public static Acl tenantWide(String tenant) {
        return of(List.of(Principal.allOf(tenant)));
    }

    public static Acl nobody() {
        return new Acl(List.of());
    }

    public boolean isEmpty() {
        return principals.isEmpty();
    }

    /** Throws if any principal belongs to a different tenant. */
    public Acl requireTenant(String tenant) {
        for (String p : principals) {
            if (!Principal.parse(p).tenant().equals(tenant)) {
                throw new IllegalArgumentException("ACL principal " + p + " is not in tenant " + tenant);
            }
        }
        return this;
    }
}
