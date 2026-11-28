package com.teambrain.permissions;

import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Everything a user matches in an ACL: their user principal, the tenant, every TeamBrain group
 * and source group they're in (nested included), and their source accounts. Sorted, immutable,
 * and empty unless the user and tenant are active.
 */
public record EffectivePrincipals(UUID tenantId, String tenantSlug, UUID userId, Status status,
        List<String> principals, Instant computedAt) {

    public enum Status {
        ACTIVE, UNKNOWN_USER, USER_DISABLED, TENANT_SUSPENDED
    }

    public EffectivePrincipals {
        principals = status == Status.ACTIVE ? List.copyOf(new TreeSet<>(principals)) : List.of();
    }

    static EffectivePrincipals none(UserRef user, String tenantSlug, Status status, Instant at) {
        return new EffectivePrincipals(user.tenantId(), tenantSlug, user.userId(), status, List.of(), at);
    }

    public boolean active() {
        return status == Status.ACTIVE;
    }

    /** Whether any ACL entry is one of ours. Plain string equality: the tenant is in every principal. */
    public boolean matchesAny(Collection<String> acl) {
        if (!active()) {
            return false;
        }
        for (String p : acl) {
            if (Collections.binarySearch(principals, p) >= 0) {
                return true;
            }
        }
        return false;
    }

    /** Group principals only ({@code g:} and {@code s:}). */
    public List<String> groups() {
        return principals.stream().filter(p -> p.startsWith("g:") || p.startsWith("s:")).toList();
    }
}
