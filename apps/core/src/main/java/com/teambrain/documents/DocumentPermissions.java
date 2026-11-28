package com.teambrain.documents;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Permission metadata of one document, for admin debugging. Never content. */
public record DocumentPermissions(UUID id, UUID tenantId, String tenantSlug, UUID connectorId, String source, String externalId,
        boolean deleted, String permissionState, String permissionNote, List<String> acl, Instant aclObservedAt,
        Instant connectorPermissionsSyncedAt, Instant permissionsAsOf) {
}
