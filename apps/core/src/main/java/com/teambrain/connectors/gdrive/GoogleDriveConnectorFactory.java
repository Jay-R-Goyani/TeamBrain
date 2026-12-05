package com.teambrain.connectors.gdrive;

import com.teambrain.connectors.http.ConnectorEndpoints;
import com.teambrain.connectors.http.SourceHttp;
import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorFactory;
import com.teambrain.connectors.spi.Credentials;
import com.teambrain.connectors.spi.OAuthSpec;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
class GoogleDriveConnectorFactory implements ConnectorFactory {

    static final String TYPE = "gdrive";
    // drive.readonly is the narrowest scope that allows downloading content and listing permissions
    static final List<String> SCOPES = List.of("https://www.googleapis.com/auth/drive.readonly");
    // optional (config syncGroupMembers): read Google Groups and their members, so group shares reach people
    static final String GROUPS_SCOPE = "https://www.googleapis.com/auth/admin.directory.group.readonly";

    static List<String> scopes(Map<String, Object> config) {
        return Boolean.TRUE.equals(config.get("syncGroupMembers"))
                ? List.of(SCOPES.getFirst(), GROUPS_SCOPE) : SCOPES;
    }

    private final SourceHttp http;
    private final ConnectorEndpoints endpoints;
    private final JsonMapper json;
    private final Clock clock;
    // a file is downloaded into memory: no larger than indexing would take
    private final long maxFileBytesLimit;

    GoogleDriveConnectorFactory(SourceHttp http, ConnectorEndpoints endpoints, JsonMapper json, Clock clock,
            @Value("${teambrain.indexing.max-document-bytes:25000000}") long maxFileBytesLimit) {
        this.http = http;
        this.endpoints = endpoints;
        this.json = json;
        this.clock = clock;
        this.maxFileBytesLimit = maxFileBytesLimit;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void validate(Map<String, Object> config) {
        if (!(config.get("clientId") instanceof String id) || id.isBlank()) {
            throw new IllegalArgumentException("config.clientId is required (OAuth client from Google Cloud)");
        }
        Object corpus = config.getOrDefault("corpus", "user");
        if (!"user".equals(corpus) && !"drive".equals(corpus)) {
            throw new IllegalArgumentException("config.corpus must be 'user' or 'drive'");
        }
        if ("drive".equals(corpus) && !(config.get("driveId") instanceof String)) {
            throw new IllegalArgumentException("config.driveId is required when corpus is 'drive'");
        }
        if (config.containsKey("tenantDomains") && !(config.get("tenantDomains") instanceof List)) {
            throw new IllegalArgumentException("config.tenantDomains must be a list of domains");
        }
        if (config.containsKey("syncGroupMembers") && !(config.get("syncGroupMembers") instanceof Boolean)) {
            throw new IllegalArgumentException("config.syncGroupMembers must be true or false");
        }
        if (config.containsKey("groupRefreshMinutes") && !(config.get("groupRefreshMinutes") instanceof Number n
                && n.intValue() >= 5 && n.intValue() <= 1440)) {
            throw new IllegalArgumentException("config.groupRefreshMinutes must be between 5 and 1440");
        }
        if (config.containsKey("maxFileBytes") && !(config.get("maxFileBytes") instanceof Number n
                && n.longValue() > 0 && n.longValue() <= maxFileBytesLimit)) {
            throw new IllegalArgumentException("config.maxFileBytes must be a number between 1 and "
                    + maxFileBytesLimit);
        }
    }

    @Override
    public Connector create(ConnectorDefinition definition, Credentials credentials) {
        return new GoogleDriveConnector(definition, credentials, http, endpoints.googleApi(), json, clock,
                maxFileBytesLimit);
    }

    @Override
    public OAuthSpec oauth(ConnectorDefinition d) {
        // offline + consent so Google returns a refresh token
        return new OAuthSpec("google", endpoints.googleAuthorize(), endpoints.googleToken(),
                (String) d.config().get("clientId"), scopes(d.config()),
                Map.of("access_type", "offline", "prompt", "consent", "include_granted_scopes", "true"), " ");
    }

    @Override
    public List<String> requiredScopes(Map<String, Object> config) {
        return scopes(config);
    }

    @Override
    public List<String> requiredSecrets(Map<String, Object> config) {
        return List.of("clientSecret");
    }

    @Override
    public Duration defaultSyncInterval() {
        return Duration.ofMinutes(2);
    }

    @Override
    public Duration defaultReconcileInterval() {
        return Duration.ofHours(24);
    }
}
