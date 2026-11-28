package com.teambrain.connectors.http;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Base URLs of the source APIs and OAuth servers. Defaults are the real services; tests point
 * them at local fakes. Not secrets.
 */
@ConfigurationProperties("teambrain.connectors.endpoints")
public record ConnectorEndpoints(
        String googleAuthorize, String googleToken, String googleApi,
        String atlassianAuthorize, String atlassianToken, String atlassianApi,
        String slackAuthorize, String slackToken, String slackApi,
        String oauthRedirectUri) {
}
