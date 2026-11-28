package com.teambrain.connectors.spi;

import java.util.Map;
import java.util.UUID;

/** A configured connector instance (a row in {@code connector}). */
public record ConnectorDefinition(UUID id, UUID tenantId, String tenantSlug, String type, String name,
        Map<String, Object> config) {

    public String requireString(String key) {
        Object v = config.get(key);
        if (!(v instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException("config." + key + " is required");
        }
        return s;
    }

    public int intOr(String key, int fallback) {
        Object v = config.get(key);
        return v instanceof Number n ? n.intValue() : fallback;
    }
}
