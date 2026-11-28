package com.teambrain.permissions;

import java.util.Objects;
import java.util.UUID;

/** A TeamBrain user, always together with the tenant they're looked up in. */
public record UserRef(UUID tenantId, UUID userId) {

    public UserRef {
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(userId, "userId");
    }
}
