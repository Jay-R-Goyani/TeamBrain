package com.teambrain.connectors;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

// What admins see. Secret values never appear, only names.
public record ConnectorView(UUID id, String tenant, String type, String name, Map<String, Object> config,
        boolean enabled, Integer syncIntervalSeconds, Integer reconcileIntervalSeconds, String authState,
        List<String> secretNames, List<String> missingSecrets, List<String> requiredScopes, SyncStatus sync,
        DocumentCounts documents, Instant createdAt) {

    public record SyncStatus(String status, Instant lastAttemptAt, Instant lastSuccessAt, String lastError,
            int consecutiveFailures, Map<String, Object> lastRun, Instant lastReconcileAt,
            Instant lastReconcileSuccessAt, Instant permissionsSyncedAt, int reconcileFailures) {
    }

    public record DocumentCounts(long live, long deleted, long quarantined) {
    }
}
