package com.teambrain.identity;

import java.util.Set;
import java.util.UUID;

/** A source account now maps to this user. {@code method}: source_id, verified_email or manual. */
public record UserLinked(UUID tenantId, UUID userId, String source, UUID identityId, String method)
        implements AccessChange {

    @Override
    public Set<UUID> affectedUsers() {
        return Set.of(userId);
    }
}
