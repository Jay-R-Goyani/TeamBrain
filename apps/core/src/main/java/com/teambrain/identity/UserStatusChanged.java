package com.teambrain.identity;

import java.util.Set;
import java.util.UUID;

/** A TeamBrain user was disabled or re-enabled. */
public record UserStatusChanged(UUID tenantId, UUID userId, String status) implements AccessChange {

    @Override
    public Set<UUID> affectedUsers() {
        return Set.of(userId);
    }
}
