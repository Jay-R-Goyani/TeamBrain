package com.teambrain.identity;

import java.util.Set;
import java.util.UUID;

/** A source account no longer maps to this user (admin unlink, email change, account moved). */
public record UserUnlinked(UUID tenantId, UUID userId, String source, UUID identityId, String reason)
        implements AccessChange {

    @Override
    public Set<UUID> affectedUsers() {
        return Set.of(userId);
    }
}
