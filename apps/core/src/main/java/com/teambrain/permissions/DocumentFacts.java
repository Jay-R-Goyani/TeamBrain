package com.teambrain.permissions;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What the permission policy needs to know about a stored document. {@code permissionsAsOf}:
 * when its ACL was last confirmed (null = never).
 */
public record DocumentFacts(UUID documentId, UUID tenantId, boolean deleted, boolean permissionsComplete,
        List<String> acl, Instant permissionsAsOf) {

    public DocumentFacts {
        acl = List.copyOf(acl);
    }
}
