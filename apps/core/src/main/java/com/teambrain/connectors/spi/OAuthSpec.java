package com.teambrain.connectors.spi;

import java.util.List;
import java.util.Map;

// OAuth 2.0 authorization-code settings. The client secret is a connector secret, not here.
public record OAuthSpec(String provider, String authorizeUrl, String tokenUrl, String clientId, List<String> scopes,
        Map<String, String> extraParams, String scopeSeparator) {
}
