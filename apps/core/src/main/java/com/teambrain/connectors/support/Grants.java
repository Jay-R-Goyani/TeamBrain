package com.teambrain.connectors.support;

import com.teambrain.permissions.Acl;
import com.teambrain.permissions.Principal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/*
 * One "who can see this" set from a source. Opaque principals can be named but not expanded
 * (e.g. a Jira application role); complete=false means we couldn't interpret what we got.
 */
public record Grants(Set<String> users, Set<String> groups, boolean everyone, Set<String> opaque, boolean complete,
        String note) {

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final Set<String> users = new LinkedHashSet<>();
        private final Set<String> groups = new LinkedHashSet<>();
        private final Set<String> opaque = new LinkedHashSet<>();
        private boolean everyone;
        private boolean complete = true;
        private final List<String> notes = new ArrayList<>();

        public Builder user(String id) {
            users.add(id);
            return this;
        }

        public Builder group(String id) {
            groups.add(id);
            return this;
        }

        public Builder everyone() {
            everyone = true;
            return this;
        }

        public Builder opaque(String id) {
            opaque.add(id);
            return this;
        }

        public Builder incomplete(String why) {
            complete = false;
            notes.add(why);
            return this;
        }

        public Builder addAll(Grants other) {
            users.addAll(other.users);
            groups.addAll(other.groups);
            opaque.addAll(other.opaque);
            everyone |= other.everyone;
            if (!other.complete) {
                incomplete(other.note);
            }
            return this;
        }

        public Grants build() {
            return new Grants(Set.copyOf(users), Set.copyOf(groups), everyone, Set.copyOf(opaque), complete,
                    notes.isEmpty() ? null : String.join("; ", notes));
        }
    }

    /** Outcome: the ACL to store, and if not complete, why (the document gets quarantined). */
    public record Resolved(Acl acl, boolean complete, String note) {
    }

    /** A single set: principals as-is, groups stay groups (resolved at read time). */
    public Resolved toAcl(String tenant, String source) {
        if (!complete) {
            return new Resolved(Acl.nobody(), false, note);
        }
        var p = new ArrayList<Principal>();
        if (everyone) {
            p.add(Principal.allOf(tenant));
        }
        users.forEach(u -> p.add(Principal.sourceUser(tenant, source, u)));
        groups.forEach(g -> p.add(Principal.sourceGroup(tenant, source, g)));
        opaque.forEach(o -> p.add(Principal.sourceGroup(tenant, source, o)));
        return new Resolved(Acl.of(p), true, null);
    }

    /**
     * Readers allowed by every set (e.g. space access AND each restricted ancestor). ACLs are
     * OR-only, so groups are expanded to users and intersected; anything unexpandable drops out,
     * which can only narrow access.
     */
    public static Resolved intersect(List<Grants> sets, String tenant, String source,
            Function<String, Optional<Set<String>>> membersOf) {
        var narrowed = new ArrayList<String>();
        for (Grants g : sets) {
            if (!g.complete) {
                return new Resolved(Acl.nobody(), false, g.note);
            }
        }
        var restricting = sets.stream().filter(g -> !g.everyone).toList();
        if (restricting.isEmpty()) {
            return new Resolved(Acl.tenantWide(tenant), true, null);
        }
        if (restricting.size() == 1) {
            return restricting.getFirst().toAcl(tenant, source);
        }
        Set<String> result = null;
        for (Grants g : restricting) {
            var users = new HashSet<>(g.users);
            for (String group : g.groups) {
                var members = membersOf.apply(group);
                if (members.isEmpty()) {
                    narrowed.add("group " + group + " has no synced members");
                } else {
                    users.addAll(members.get());
                }
            }
            if (!g.opaque.isEmpty()) {
                narrowed.add("can't expand " + g.opaque);
            }
            if (result == null) {
                result = users;
            } else {
                result.retainAll(users);
            }
        }
        var p = result.stream().sorted().map(u -> Principal.sourceUser(tenant, source, u)).toList();
        return new Resolved(Acl.of(p), true, narrowed.isEmpty() ? null : "narrowed: " + String.join("; ", narrowed));
    }
}
