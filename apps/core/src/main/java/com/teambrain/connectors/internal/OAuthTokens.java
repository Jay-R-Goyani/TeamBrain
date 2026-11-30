package com.teambrain.connectors.internal;

import com.teambrain.connectors.http.ConnectorEndpoints;
import com.teambrain.connectors.http.SourceHttp;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorException;
import com.teambrain.connectors.spi.OAuthSpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

// Authorization-code flow plus refresh. Tokens live in connector_secret under oauth.*.
@Component
public class OAuthTokens {

    private static final Logger log = LoggerFactory.getLogger(OAuthTokens.class);
    private static final Duration STATE_TTL = Duration.ofMinutes(10);
    private static final Duration EXPIRY_SKEW = Duration.ofSeconds(60);

    static final String ACCESS = "oauth.access_token";
    static final String REFRESH = "oauth.refresh_token";
    static final String EXPIRES = "oauth.expires_at";

    private final JdbcClient jdbc;
    private final SecretStore secrets;
    private final SourceHttp http;
    private final ConnectorEndpoints endpoints;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    private final TransactionTemplate tx;

    OAuthTokens(JdbcClient jdbc, SecretStore secrets, SourceHttp http, ConnectorEndpoints endpoints, Clock clock,
            PlatformTransactionManager transactions) {
        this.tx = new TransactionTemplate(transactions);
        this.jdbc = jdbc;
        this.secrets = secrets;
        this.http = http;
        this.endpoints = endpoints;
        this.clock = clock;
    }

    public String authorizationUrl(ConnectorDefinition def, OAuthSpec spec) {
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String state = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        jdbc.sql("INSERT INTO oauth_state (state_hash, connector_id, tenant_id, expires_at) VALUES (?, ?, ?, ?)")
                .params(hash(state), def.id(), def.tenantId(), Timestamp.from(clock.instant().plus(STATE_TTL)))
                .update();
        var params = new LinkedHashMap<String, String>();
        params.put("client_id", spec.clientId());
        params.put("redirect_uri", endpoints.oauthRedirectUri());
        params.put("response_type", "code");
        params.put("state", state);
        params.put("scope", String.join(spec.scopeSeparator(), spec.scopes()));
        params.putAll(spec.extraParams());
        StringBuilder url = new StringBuilder(spec.authorizeUrl()).append('?');
        params.forEach((k, v) -> url.append(SourceHttp.enc(k)).append('=').append(SourceHttp.enc(v)).append('&'));
        return url.substring(0, url.length() - 1);
    }

    /** Validates and consumes the state; returns the connector it was issued for. */
    @Transactional
    public UUID consumeState(String state) {
        var row = jdbc.sql("DELETE FROM oauth_state WHERE state_hash = ? RETURNING connector_id, expires_at")
                .param(hash(state)).query().listOfRows();
        if (row.isEmpty()) {
            throw new IllegalArgumentException("unknown or already used OAuth state");
        }
        if (((Timestamp) row.getFirst().get("expires_at")).toInstant().isBefore(clock.instant())) {
            throw new IllegalArgumentException("OAuth state expired; start the authorization again");
        }
        return (UUID) row.getFirst().get("connector_id");
    }

    /** Exchanges the code; returns the provider's token response (for provider-specific fields). */
    public JsonNode exchange(ConnectorDefinition def, OAuthSpec spec, String code) throws ConnectorException {
        String clientSecret = secrets.get(def.id(), "clientSecret")
                .orElseThrow(() -> ConnectorException.permanent("connector has no clientSecret"));
        JsonNode token = http.postForm(spec.tokenUrl(), Map.of(
                "grant_type", "authorization_code",
                "code", code,
                "redirect_uri", endpoints.oauthRedirectUri(),
                "client_id", spec.clientId(),
                "client_secret", clientSecret), null);
        if (token.has("ok") && !token.path("ok").asBoolean()) {
            throw ConnectorException.auth("token exchange refused: " + token.path("error").asString("unknown"));
        }
        store(def, token);
        return token;
    }

    // a refresh failure carried out of the transaction (which rolls back); reauthorize = the provider refused it
    private static final class RefreshFailed extends RuntimeException {
        final transient ConnectorException cause;
        final boolean reauthorize;

        RefreshFailed(ConnectorException cause, boolean reauthorize) {
            super(cause.getMessage(), null, false, false);
            this.cause = cause;
            this.reauthorize = reauthorize;
        }
    }

    // advisory locks with two keys live apart from the one-key session locks of syncs (ConnectorLocks)
    private static final int REFRESH_LOCK_CLASS = 0x0A07;

    /**
     * A valid access token, refreshed when it is about to expire. The refresh runs under a
     * per-connector transaction lock shared by every instance, re-reads the token first (another
     * instance may just have refreshed it), and stores access token, rotated refresh token and expiry
     * in one transaction: a race or a crash can't lose the refresh token Atlassian rotates.
     */
    public synchronized String accessToken(ConnectorDefinition def, OAuthSpec spec) throws ConnectorException {
        String valid = valid(def);
        if (valid != null) {
            return valid;
        }
        try {
            return tx.execute(status -> {
                jdbc.sql("SELECT 1 FROM pg_advisory_xact_lock(?, ?)").params(REFRESH_LOCK_CLASS, def.id().hashCode())
                        .query(Integer.class).single();
                String again = valid(def);
                return again != null ? again : refresh(def, spec);
            });
        } catch (RefreshFailed e) {
            if (e.reauthorize) {
                markReauthorize(def.id());
            }
            throw e.cause;
        }
    }

    private String valid(ConnectorDefinition def) {
        var access = secrets.get(def.id(), ACCESS);
        var expires = secrets.get(def.id(), EXPIRES).map(Instant::parse);
        return access.isPresent() && (expires.isEmpty() || expires.get().minus(EXPIRY_SKEW).isAfter(clock.instant()))
                ? access.get() : null;
    }

    private String refresh(ConnectorDefinition def, OAuthSpec spec) {
        String refresh = secrets.get(def.id(), REFRESH).orElseThrow(() -> new RefreshFailed(
                ConnectorException.auth("access token expired and there is no refresh token; reauthorize"), true));
        JsonNode token;
        try {
            token = http.postForm(spec.tokenUrl(), Map.of(
                    "grant_type", "refresh_token",
                    "refresh_token", refresh,
                    "client_id", spec.clientId(),
                    "client_secret", secrets.get(def.id(), "clientSecret").orElse("")), null);
        } catch (ConnectorException e) {
            if (e.retryable()) {
                throw new RefreshFailed(e, false);
            }
            // invalid_grant and friends: the user revoked access or the token rotated away
            throw new RefreshFailed(ConnectorException.auth("token refresh rejected; reauthorize the connector"), true);
        }
        if (token.has("ok") && !token.path("ok").asBoolean()) {
            throw new RefreshFailed(ConnectorException.auth("token refresh rejected: " + token.path("error").asString("unknown")),
                    true);
        }
        try {
            store(def, token);
        } catch (ConnectorException e) {
            throw new RefreshFailed(e, false);
        }
        log.debug("Refreshed access token for connector {}", def.id());
        return token.path("access_token").asString();
    }

    public void expireAccessToken(UUID connectorId) {
        secrets.put(connectorId, EXPIRES, Instant.EPOCH.toString());
    }

    private void store(ConnectorDefinition def, JsonNode token) throws ConnectorException {
        String access = token.path("access_token").asString(null);
        if (access == null || access.isBlank()) {
            throw ConnectorException.auth("token response had no access_token");
        }
        secrets.put(def.id(), ACCESS, access);
        if (token.hasNonNull("refresh_token")) {
            // Atlassian rotates refresh tokens: always keep the latest one
            secrets.put(def.id(), REFRESH, token.path("refresh_token").asString());
        }
        if (token.hasNonNull("expires_in")) {
            secrets.put(def.id(), EXPIRES, clock.instant().plusSeconds(token.path("expires_in").asLong()).toString());
        } else {
            secrets.delete(def.id(), EXPIRES);
        }
        jdbc.sql("UPDATE connector SET auth_state = 'authorized', updated_at = now() WHERE id = ?").param(def.id())
                .update();
    }

    void markReauthorize(UUID connectorId) {
        jdbc.sql("UPDATE connector SET auth_state = 'reauthorization_required', updated_at = now() WHERE id = ?")
                .param(connectorId).update();
    }

    private static String hash(String state) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(state.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
