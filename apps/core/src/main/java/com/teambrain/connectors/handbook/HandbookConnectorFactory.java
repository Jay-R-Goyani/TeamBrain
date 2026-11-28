package com.teambrain.connectors.handbook;

import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorFactory;
import com.teambrain.connectors.spi.Credentials;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * The public GitLab handbook (https://handbook.gitlab.com), read from a local clone of
 * https://gitlab.com/gitlab-com/content-sites/handbook. Config:
 *
 * <pre>
 *   repoPath      local clone (required; `make handbook-clone` creates one)
 *   contentDir    folder with the pages (default content/handbook)
 *   baseUrl       site URL pages are served from (default https://handbook.gitlab.com)
 *   pageSize      files per page (default 100)
 *   maxFileBytes  larger files are skipped (default 1000000)
 * </pre>
 */
@Component
class HandbookConnectorFactory implements ConnectorFactory {

    static final String TYPE = "gitlab-handbook";

    private final JsonMapper json;
    private final Clock clock;

    HandbookConnectorFactory(JsonMapper json, Clock clock) {
        this.json = json;
        this.clock = clock;
    }

    // handbook pages are always tenant-wide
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
        if (!(config.get("repoPath") instanceof String p) || p.isBlank()) {
            throw new IllegalArgumentException("config.repoPath is required (a local clone of the handbook)");
        }
        if (config.get("contentDir") instanceof String dir && (dir.startsWith("/") || dir.contains(".."))) {
            throw new IllegalArgumentException("config.contentDir must be a relative path inside the repository");
        }
    }

    @Override
    public Connector create(ConnectorDefinition d, Credentials credentials) {
        var settings = new HandbookConnector.Settings(
                Path.of(d.requireString("repoPath")).toAbsolutePath().normalize(),
                (String) d.config().getOrDefault("contentDir", "content/handbook"),
                (String) d.config().getOrDefault("baseUrl", "https://handbook.gitlab.com"),
                d.intOr("pageSize", 100),
                d.intOr("maxFileBytes", 1_000_000));
        return new HandbookConnector(settings, json, clock);
    }
}
