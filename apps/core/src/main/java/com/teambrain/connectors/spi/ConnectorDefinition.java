package com.teambrain.connectors.spi;

import java.util.Map;
import java.util.UUID;

/**
 * A configured connector instance (a row in {@code connector}). {@code sourceKey} names what it brings in:
 * the document source and the source part of its principals ({@code i:/s:<tenant>:<sourceKey>:...}). It is
 * the type for a workspace's first connector of that type, and {@code <type>.<name>} for further ones (a
 * second Jira site), so two connectors of one type never share documents, ids or principals.
 */
public record ConnectorDefinition(UUID id, UUID tenantId, String tenantSlug, String type, String name,
        Map<String, Object> config, String sourceKey) {

    public ConnectorDefinition {
        sourceKey = sourceKey == null ? type : sourceKey;
    }

    public ConnectorDefinition(UUID id, UUID tenantId, String tenantSlug, String type, String name,
            Map<String, Object> config) {
        this(id, tenantId, tenantSlug, type, name, config, type);
    }

    /** The connector type behind a document source or principal source ("jira.eu" → "jira"). */
    public static String typeOf(String sourceKey) {
        if (sourceKey == null) {
            return null;
        }
        int dot = sourceKey.indexOf('.');
        return dot < 0 ? sourceKey : sourceKey.substring(0, dot);
    }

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
