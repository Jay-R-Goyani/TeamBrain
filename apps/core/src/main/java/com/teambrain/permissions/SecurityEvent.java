package com.teambrain.permissions;

import java.util.Map;
import java.util.UUID;

/**
 * A security-relevant outcome worth keeping (the audit module stores these): a cross-tenant
 * attempt, a revocation found at the source, a failed source check, an admin action.
 * Ids and reasons only; never document content, titles or credentials.
 */
public record SecurityEvent(UUID tenantId, String actor, String action, String subjectType, String subjectId,
        Map<String, Object> details) {

    public SecurityEvent {
        details = details == null ? Map.of() : Map.copyOf(details);
    }
}
