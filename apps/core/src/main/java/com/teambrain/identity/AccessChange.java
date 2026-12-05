package com.teambrain.identity;

import java.util.Set;
import java.util.UUID;

/**
 * Something that may change which principals a user has. Published in the transaction that made
 * the change; the permissions module drops cached principal sets for {@link #affectedUsers()}
 * (or the whole tenant) and the audit module records it.
 */
public sealed interface AccessChange
        permits UserLinked, UserUnlinked, UserStatusChanged, SourceAccountChanged, MembershipChanged,
        TenantStatusChanged, UserProvisioned {

    UUID tenantId();

    Set<UUID> affectedUsers();

    default boolean wholeTenant() {
        return false;
    }
}
