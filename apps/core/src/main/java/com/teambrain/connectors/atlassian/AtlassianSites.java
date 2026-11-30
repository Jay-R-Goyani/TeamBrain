package com.teambrain.connectors.atlassian;

import com.teambrain.connectors.http.ConnectorEndpoints;
import com.teambrain.connectors.internal.ConnectorsProperties;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Which Atlassian site URLs a connector may call. The site comes from a workspace admin, and the
 * server sends the connector's credentials to it, so it must be an Atlassian Cloud site
 * (https://&lt;name&gt;.atlassian.net, see teambrain.connectors.allowed-site-suffixes), never an
 * internal address. Plain-http localhost sites are accepted only when the Atlassian endpoints of
 * this server are local themselves, i.e. in tests against fakes.
 */
@Component
public class AtlassianSites {

    private final List<String> suffixes;
    private final boolean localAllowed;

    @Autowired
    AtlassianSites(ConnectorsProperties props, ConnectorEndpoints endpoints) {
        this(props.allowedSiteSuffixes(), isLocal(endpoints.atlassianApi()));
    }

    public AtlassianSites(List<String> suffixes, boolean localAllowed) {
        this.suffixes = suffixes.stream().map(s -> s.toLowerCase(Locale.ROOT)).filter(s -> !s.isBlank())
                .map(s -> s.startsWith(".") ? s : "." + s).toList();
        this.localAllowed = localAllowed;
    }

    /** The parsed site URL; IllegalArgumentException if it isn't one we may call. */
    public URI check(Object siteUrl) {
        if (!(siteUrl instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException("config.siteUrl is required, e.g. https://kayzen.atlassian.net");
        }
        URI uri;
        try {
            uri = new URI(s.strip());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("config.siteUrl is not a valid URL");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        boolean clean = uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null;
        if (clean && localAllowed && isLocalHost(host) && ("http".equals(scheme) || "https".equals(scheme))) {
            return uri;
        }
        boolean allowedHost = suffixes.stream().anyMatch(suffix -> host.endsWith(suffix)
                && host.length() > suffix.length() && host.substring(0, host.length() - suffix.length())
                        .matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?"));
        if (!clean || !"https".equals(scheme) || !allowedHost || (uri.getPort() != -1 && uri.getPort() != 443)) {
            throw new IllegalArgumentException("config.siteUrl must be an Atlassian Cloud site like "
                    + "https://kayzen.atlassian.net (allowed: " + String.join(", ", suffixes) + ")");
        }
        return uri;
    }

    static boolean isLocal(String url) {
        try {
            return url != null && isLocalHost(URI.create(url).getHost());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isLocalHost(String host) {
        return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host);
    }
}
