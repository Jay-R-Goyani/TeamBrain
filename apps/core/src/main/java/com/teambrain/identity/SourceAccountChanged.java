package com.teambrain.identity;

import java.util.Set;
import java.util.UUID;

/** A mapped source account was deactivated, deleted or came back. */
public record SourceAccountChanged(UUID tenantId, UUID userId, String source, UUID identityId, String status)
        implements AccessChange {

    @Override
    public Set<UUID> affectedUsers() {
        return Set.of(userId);
    }
}
