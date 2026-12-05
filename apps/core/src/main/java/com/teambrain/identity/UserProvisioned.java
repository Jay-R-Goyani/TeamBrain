package com.teambrain.identity;

import java.util.Set;
import java.util.UUID;

/**
 * A user signed in for the first time and got a TeamBrain account ({@code method = created}), or an
 * imported user without a sign-in yet was bound to their identity-provider subject ({@code linked}).
 */
public record UserProvisioned(UUID tenantId, UUID userId, String method) implements AccessChange {

    @Override
    public Set<UUID> affectedUsers() {
        return Set.of(userId);
    }
}
