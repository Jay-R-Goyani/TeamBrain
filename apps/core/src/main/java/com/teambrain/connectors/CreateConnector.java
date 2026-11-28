package com.teambrain.connectors;

import java.util.Map;

/** Request to register a connector. {@code secrets} are encrypted and never returned. */
public record CreateConnector(String tenant, String type, String name, Map<String, Object> config,
        Map<String, String> secrets, boolean enabled, Integer syncIntervalSeconds, Integer reconcileIntervalSeconds) {

    public CreateConnector {
        config = config == null ? Map.of() : Map.copyOf(config);
        secrets = secrets == null ? Map.of() : Map.copyOf(secrets);
    }

    public CreateConnector(String tenant, String type, String name, Map<String, Object> config,
            Map<String, String> secrets, boolean enabled, Integer syncIntervalSeconds) {
        this(tenant, type, name, config, secrets, enabled, syncIntervalSeconds, null);
    }

    @Override
    public String toString() {
        return "CreateConnector[tenant=" + tenant + ", type=" + type + ", name=" + name + ", secrets="
                + secrets.keySet() + "]";
    }
}
