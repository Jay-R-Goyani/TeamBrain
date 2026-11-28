package com.teambrain.identity;

import java.util.Set;
import java.util.UUID;

/**
 * Group membership changed. {@code source} is the connector type for source groups, or
 * {@code teambrain} for TeamBrain's own groups. {@code wholeTenant}: too broad to list users.
 */
public record MembershipChanged(UUID tenantId, String source, Set<UUID> affectedUsers, boolean wholeTenant)
        implements AccessChange {

    public MembershipChanged {
        affectedUsers = Set.copyOf(affectedUsers);
    }
}
