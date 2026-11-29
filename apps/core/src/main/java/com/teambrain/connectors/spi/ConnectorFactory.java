package com.teambrain.connectors.spi;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** One per source type; Spring beans implementing this are picked up automatically. */
public interface ConnectorFactory {

    /** Source type, e.g. {@code kayzen}. Also used as the document {@code source}. */
    String type();

    /** Checks the (non-secret) settings; throw {@link IllegalArgumentException} with a clear message. */
    void validate(Map<String, Object> config);

    Connector create(ConnectorDefinition definition, Credentials credentials);

    /** OAuth settings if this connector is authorized with OAuth (null otherwise). */
    default OAuthSpec oauth(ConnectorDefinition definition) {
        return null;
    }

    /** Scopes/permissions the connector needs at the source, for display. */
    default List<String> requiredScopes(Map<String, Object> config) {
        return List.of();
    }

    /** Secrets this type expects (names only), for display and validation. */
    default List<String> requiredSecrets(Map<String, Object> config) {
        return List.of();
    }

    /** Suggested incremental interval when a connector doesn't set one. */
    default Duration defaultSyncInterval() {
        return null;
    }

    /**
     * True if an incremental sync sees every permission change (e.g. Drive's change feed reports
     * sharing changes). Otherwise only a reconcile confirms that stored permissions are current.
     */
    default boolean incrementalSyncTracksPermissions() {
        return false;
    }

    /** Suggested full reconciliation interval (null = never automatically). */
    default Duration defaultReconcileInterval() {
        return null;
    }
}
