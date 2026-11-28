package com.teambrain.identity;

import java.util.Set;
import java.util.UUID;

/** A tenant was suspended or reactivated: every user's access changes. */
public record TenantStatusChanged(UUID tenantId, String status) implements AccessChange {

    @Override
    public Set<UUID> affectedUsers() {
        return Set.of();
    }

    @Override
    public boolean wholeTenant() {
        return true;
    }
}
