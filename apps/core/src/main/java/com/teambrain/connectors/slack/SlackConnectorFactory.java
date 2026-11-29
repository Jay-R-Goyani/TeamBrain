package com.teambrain.connectors.slack;

import com.teambrain.connectors.http.ConnectorEndpoints;
import com.teambrain.connectors.http.SourceHttp;
import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorFactory;
import com.teambrain.connectors.spi.Credentials;
import com.teambrain.connectors.spi.OAuthSpec;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
class SlackConnectorFactory implements ConnectorFactory {

    static final String TYPE = "slack";
    static final List<String> PUBLIC_SCOPES = List.of("channels:read", "channels:history", "users:read",
            "users:read.email");
    static final List<String> PRIVATE_SCOPES = List.of("groups:read", "groups:history");

    private final SourceHttp http;
    private final ConnectorEndpoints endpoints;
    private final JsonMapper json;
    private final Clock clock;

    SlackConnectorFactory(SourceHttp http, ConnectorEndpoints endpoints, JsonMapper json, Clock clock) {
        this.http = http;
        this.endpoints = endpoints;
        this.json = json;
        this.clock = clock;
    }

    // documents name only their channel; channel membership (which includes the workspace group
    // for public channels, so privacy too) is re-read on every run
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
        Object mode = config.getOrDefault("authMode", "oauth");
        if ("oauth".equals(mode) && !(config.get("clientId") instanceof String)) {
            throw new IllegalArgumentException("config.clientId is required for authMode oauth");
        }
        if (!"oauth".equals(mode) && !"token".equals(mode)) {
            throw new IllegalArgumentException("config.authMode must be oauth or token");
        }
        if (config.containsKey("channels") && !(config.get("channels") instanceof List)) {
            throw new IllegalArgumentException("config.channels must be a list of channel ids");
        }
    }

    @Override
    public Connector create(ConnectorDefinition definition, Credentials credentials) {
        return new SlackConnector(definition, credentials, http, endpoints.slackApi(), json, clock);
    }

    @Override
    public OAuthSpec oauth(ConnectorDefinition d) {
        if (!"oauth".equals(d.config().getOrDefault("authMode", "oauth"))) {
            return null;
        }
        return new OAuthSpec("slack", endpoints.slackAuthorize(), endpoints.slackToken(),
                (String) d.config().get("clientId"), requiredScopes(d.config()), Map.of(), ",");
    }

    @Override
    public List<String> requiredScopes(Map<String, Object> config) {
        var scopes = new ArrayList<>(PUBLIC_SCOPES);
        if (!Boolean.FALSE.equals(config.get("joinPublicChannels"))) {
            scopes.add("channels:join");
        }
        if (Boolean.TRUE.equals(config.get("includePrivateChannels"))) {
            scopes.addAll(PRIVATE_SCOPES);
        }
        return scopes;
    }

    @Override
    public List<String> requiredSecrets(Map<String, Object> config) {
        return "token".equals(config.get("authMode")) ? List.of("botToken") : List.of("clientSecret");
    }

    @Override
    public Duration defaultSyncInterval() {
        return Duration.ofMinutes(2);
    }

    @Override
    public Duration defaultReconcileInterval() {
        return Duration.ofHours(6);
    }
}
