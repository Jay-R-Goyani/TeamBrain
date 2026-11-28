package com.teambrain.connectors;

import java.util.Map;

/** Request to register a connector. {@code secrets} are encrypted and never returned. */
public record CreateConnector(String tenant, String type, String name, Map<String, Object> config,
        Map<String, String> secrets, boolean enabled, Integer syncIntervalSeconds) {

    public CreateConnector {
        config = config == null ? Map.of() : Map.copyOf(config);
        secrets = secrets == null ? Map.of() : Map.copyOf(secrets);
    }

    @Override
    public String toString() {
        return "CreateConnector[tenant=" + tenant + ", type=" + type + ", name=" + name + ", secrets="
                + secrets.keySet() + "]";
    }
}
