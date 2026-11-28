package com.teambrain.connectors;

import java.util.Map;

// Partial update; null fields are left alone. clear* = reset the interval to the default.
public record UpdateConnector(String name, Map<String, Object> config, Boolean enabled, Integer syncIntervalSeconds,
        Integer reconcileIntervalSeconds, boolean clearSyncInterval, boolean clearReconcileInterval) {
}
