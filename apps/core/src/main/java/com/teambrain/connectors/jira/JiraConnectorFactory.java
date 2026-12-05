package com.teambrain.connectors.jira;

import com.teambrain.connectors.atlassian.AtlassianClient;
import com.teambrain.connectors.atlassian.AtlassianSites;
import com.teambrain.connectors.http.ConnectorEndpoints;
import com.teambrain.connectors.http.SourceHttp;
import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorFactory;
import com.teambrain.connectors.spi.Credentials;
import com.teambrain.connectors.spi.OAuthSpec;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
class JiraConnectorFactory implements ConnectorFactory {

    static final String TYPE = "jira";
    // manage:jira-configuration is needed to read security-level and group members; without it
    // secured issues stay quarantined
    static final List<String> SCOPES = List.of("read:jira-work", "read:jira-user", "manage:jira-configuration",
            "offline_access");
    // config allowIssueCreation: approved "create Jira issue" actions (action-mode live) need to write
    static final String WRITE_SCOPE = "write:jira-work";

    static List<String> scopes(Map<String, Object> config) {
        if (!Boolean.TRUE.equals(config.get("allowIssueCreation"))) {
            return SCOPES;
        }
        var out = new java.util.ArrayList<>(SCOPES);
        out.add(out.size() - 1, WRITE_SCOPE);
        return List.copyOf(out);
    }

    private final SourceHttp http;
    private final ConnectorEndpoints endpoints;
    private final AtlassianSites sites;
    private final JsonMapper json;

    JiraConnectorFactory(SourceHttp http, ConnectorEndpoints endpoints, AtlassianSites sites, JsonMapper json) {
        this.sites = sites;
        this.http = http;
        this.endpoints = endpoints;
        this.json = json;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void validate(Map<String, Object> config) {
        AtlassianClient.validate(config, sites);
        if (config.containsKey("projects") && !(config.get("projects") instanceof List)) {
            throw new IllegalArgumentException("config.projects must be a list of project keys");
        }
        if (config.containsKey("allowIssueCreation") && !(config.get("allowIssueCreation") instanceof Boolean)) {
            throw new IllegalArgumentException("config.allowIssueCreation must be true or false");
        }
        Object appRole = config.getOrDefault("applicationRoleAccess", "none");
        if (!"none".equals(appRole) && !"tenant".equals(appRole)) {
            throw new IllegalArgumentException("config.applicationRoleAccess must be 'none' or 'tenant'");
        }
    }

    @Override
    public Connector create(ConnectorDefinition definition, Credentials credentials) {
        return new JiraConnector(definition, credentials, http, endpoints.atlassianApi(), sites, json);
    }

    @Override
    public OAuthSpec oauth(ConnectorDefinition d) {
        if (!AtlassianClient.isOAuth(d.config())) {
            return null;
        }
        return new OAuthSpec("atlassian", endpoints.atlassianAuthorize(), endpoints.atlassianToken(),
                (String) d.config().get("clientId"), scopes(d.config()), Map.of("audience", "api.atlassian.com", "prompt", "consent"),
                " ");
    }

    @Override
    public List<String> requiredScopes(Map<String, Object> config) {
        return AtlassianClient.isOAuth(config) ? scopes(config)
                : List.of("API token of a Jira admin (needed to read permission schemes and security levels)");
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
        // catches deleted issues and permission scheme edits when webhooks aren't set up
        return Duration.ofMinutes(30);
    }
}
