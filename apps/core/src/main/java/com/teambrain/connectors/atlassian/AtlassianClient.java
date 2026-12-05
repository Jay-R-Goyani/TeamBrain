package com.teambrain.connectors.atlassian;

import com.teambrain.connectors.http.SourceHttp;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorException;
import com.teambrain.connectors.spi.Credentials;
import java.net.URI;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/*
 * Confluence and Jira share auth. Two modes:
 *   api_token: https://<site>.atlassian.net + Basic email:apiToken (simplest for local dev)
 *   oauth:     https://api.atlassian.com/ex/<product>/<cloudId> + Bearer (3LO, refreshable)
 */
public final class AtlassianClient {

    private final SourceHttp http;
    private final SourceHttp.Auth auth;
    private final String base;

    private AtlassianClient(SourceHttp http, SourceHttp.Auth auth, String base) {
        this.http = http;
        this.auth = auth;
        this.base = base;
    }

    public static AtlassianClient create(ConnectorDefinition def, Credentials credentials, SourceHttp http,
            String apiGateway, String product, AtlassianSites sites) throws ConnectorException {
        try {
            // checked again here: the config may predate the rule, or have been written around the API
            sites.check(def.config().get("siteUrl"));
        } catch (IllegalArgumentException e) {
            throw ConnectorException.permanent(e.getMessage());
        }
        String site = trimSlash(def.requireString("siteUrl"));
        if (!isOAuth(def.config())) {
            String email = def.requireString("email");
            String token = credentials.get("apiToken")
                    .orElseThrow(() -> ConnectorException.permanent("secret 'apiToken' is not set"));
            return new AtlassianClient(http, SourceHttp.Auth.basic(email, token), site);
        }
        var auth = SourceHttp.Auth.bearer(new SourceHttp.TokenSource() {
            @Override
            public String token() throws ConnectorException {
                return credentials.accessToken();
            }

            @Override
            public void invalidate() {
                credentials.invalidateAccessToken();
            }
        });
        String cloudId = (String) def.config().get("cloudId");
        if (cloudId == null) {
            // the token can see several sites; pick the configured one
            for (JsonNode r : http.getJson(trimSlash(apiGateway) + "/oauth/token/accessible-resources", auth)) {
                if (site.equalsIgnoreCase(trimSlash(r.path("url").asString("")))) {
                    cloudId = r.path("id").asString();
                }
            }
            if (cloudId == null) {
                throw ConnectorException.permanent("the authorized account can't access " + site);
            }
        }
        return new AtlassianClient(http, auth, trimSlash(apiGateway) + "/ex/" + product + "/" + cloudId);
    }

    public static boolean isOAuth(Map<String, Object> config) {
        return "oauth".equals(config.getOrDefault("authMode", "api_token"));
    }

    public static void validate(Map<String, Object> config, AtlassianSites sites) {
        sites.check(config.get("siteUrl"));
        Object mode = config.getOrDefault("authMode", "api_token");
        if ("api_token".equals(mode)) {
            if (!(config.get("email") instanceof String)) {
                throw new IllegalArgumentException("config.email is required for authMode api_token");
            }
        } else if ("oauth".equals(mode)) {
            if (!(config.get("clientId") instanceof String)) {
                throw new IllegalArgumentException("config.clientId is required for authMode oauth");
            }
        } else {
            throw new IllegalArgumentException("config.authMode must be api_token or oauth");
        }
    }

    public static List<String> requiredSecrets(Map<String, Object> config) {
        return isOAuth(config) ? List.of("clientSecret") : List.of("apiToken");
    }

    public JsonNode get(String pathAndQuery) throws ConnectorException {
        return http.getJson(base + pathAndQuery, auth);
    }

    public JsonNode post(String path, Object body) throws ConnectorException {
        return http.postJson(base + path, body, auth);
    }

    /** Follows a "next" link returned by the API (relative to the site/gateway base). */
    public JsonNode next(String link) throws ConnectorException {
        if (!link.startsWith("http")) {
            return http.getJson(base + link, auth);
        }
        // an absolute link from the response: only followed to the host we're already talking to
        try {
            if (!SourceHttp.sameOrigin(URI.create(base), URI.create(link))) {
                throw ConnectorException.permanent("the API returned a next link to another host; not followed");
            }
        } catch (IllegalArgumentException e) {
            throw ConnectorException.permanent("the API returned an invalid next link");
        }
        return http.getJson(link, auth);
    }

    public String base() {
        return base;
    }

    static String trimSlash(String s) {
        return s.replaceAll("/+$", "");
    }
}
