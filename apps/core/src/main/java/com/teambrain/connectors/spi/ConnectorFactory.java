package com.teambrain.connectors.spi;

import java.util.Map;

/** One per source type; Spring beans implementing this are picked up automatically. */
public interface ConnectorFactory {

    /** Source type, e.g. {@code acme}. Also used as the document {@code source}. */
    String type();

    /** Checks the (non-secret) settings; throw {@link IllegalArgumentException} with a clear message. */
    void validate(Map<String, Object> config);

    Connector create(ConnectorDefinition definition, SecretResolver secrets);
}
