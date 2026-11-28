package com.teambrain.connectors.acme;

import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorFactory;
import com.teambrain.connectors.spi.Credentials;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the Acme Retail dataset from acme/acme_gen. Config:
 *
 * <pre>
 *   path      directory written by `python -m acme_gen generate` (required)
 *   pageSize  objects per page (default 200)
 * </pre>
 */
@Component
class AcmeConnectorFactory implements ConnectorFactory {

    static final String TYPE = "acme";

    private final JsonMapper json;

    AcmeConnectorFactory(JsonMapper json) {
        this.json = json;
    }

    // every changed dataset is walked in full, so a successful run means
    // every ACL is current
    @Override
    public boolean incrementalSyncTracksPermissions() {
        return true;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void validate(Map<String, Object> config) {
        if (!(config.get("path") instanceof String p) || p.isBlank()) {
            throw new IllegalArgumentException("config.path is required (the generated dataset directory)");
        }
        if (config.get("pageSize") instanceof Number n && (n.intValue() < 1 || n.intValue() > 5000)) {
            throw new IllegalArgumentException("config.pageSize must be between 1 and 5000");
        }
    }

    @Override
    public Connector create(ConnectorDefinition definition, Credentials credentials) {
        return new AcmeConnector(Path.of(definition.requireString("path")), definition.intOr("pageSize", 200),
                json);
    }
}
