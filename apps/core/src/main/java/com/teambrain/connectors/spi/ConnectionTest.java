package com.teambrain.connectors.spi;

import java.util.Map;

/** Result of a quick, read-only check that the credentials and config work. */
public record ConnectionTest(boolean ok, String detail, Map<String, Object> info) {

    public static ConnectionTest ok(String detail, Map<String, Object> info) {
        return new ConnectionTest(true, detail, info == null ? Map.of() : Map.copyOf(info));
    }

    public static ConnectionTest failed(String detail) {
        return new ConnectionTest(false, detail, Map.of());
    }
}
