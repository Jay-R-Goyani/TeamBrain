package com.teambrain.connectors.confluence;

import com.teambrain.connectors.atlassian.AtlassianClient;
import com.teambrain.connectors.atlassian.AtlassianSites;
import com.teambrain.connectors.http.ConnectorEndpoints;
import com.teambrain.connectors.http.SourceHttp;
import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorFactory;
import com.teambrain.connectors.spi.Credentials;
import com.teambrain.connectors.spi.OAuthSpec;
import com.teambrain.identity.SourceIdentities;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
class ConfluenceConnectorFactory implements ConnectorFactory {

    static final String TYPE = "confluence";
    // read-only scopes for the endpoints the connector calls (classic + granular, as Atlassian requires for v1/v2)
    static final List<String> SCOPES = List.of("read:confluence-content.all", "search:confluence",
            "read:confluence-groups", "read:confluence-user", "read:space:confluence", "read:page:confluence",
            "read:content.metadata:confluence", "offline_access");

    private final SourceHttp http;
    private final ConnectorEndpoints endpoints;
    private final AtlassianSites sites;
    private final SourceIdentities identities;
    private final JsonMapper json;

    ConfluenceConnectorFactory(SourceHttp http, ConnectorEndpoints endpoints, AtlassianSites sites,
            SourceIdentities identities,
            JsonMapper json) {
        this.http = http;
        this.endpoints = endpoints;
        this.sites = sites;
        this.identities = identities;
        this.json = json;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void validate(Map<String, Object> config) {
        AtlassianClient.validate(config, sites);
        if (config.containsKey("spaces") && !(config.get("spaces") instanceof List)) {
            throw new IllegalArgumentException("config.spaces must be a list of space keys");
        }
    }

    @Override
    public Connector create(ConnectorDefinition definition, Credentials credentials) {
        return new ConfluenceConnector(definition, credentials, http, endpoints.atlassianApi(), sites, identities,
                json);
    }

    @Override
    public OAuthSpec oauth(ConnectorDefinition d) {
        if (!AtlassianClient.isOAuth(d.config())) {
            return null;
        }
        return new OAuthSpec("atlassian", endpoints.atlassianAuthorize(), endpoints.atlassianToken(),
                (String) d.config().get("clientId"), SCOPES, Map.of("audience", "api.atlassian.com", "prompt", "consent"),
                " ");
    }

    @Override
    public List<String> requiredScopes(Map<String, Object> config) {
        return AtlassianClient.isOAuth(config) ? SCOPES
                : List.of("API token of a user who can view the spaces, their permissions and page restrictions");
    }

    @Override
    public List<String> requiredSecrets(Map<String, Object> config) {
        return AtlassianClient.requiredSecrets(config);
    }

    @Override
    public Duration defaultSyncInterval() {
        return Duration.ofMinutes(2);
    }

    @Override
    public Duration defaultReconcileInterval() {
        // restriction edits don't change a page's version, so drift is only caught here (or by webhooks)
        return Duration.ofMinutes(30);
    }
}
