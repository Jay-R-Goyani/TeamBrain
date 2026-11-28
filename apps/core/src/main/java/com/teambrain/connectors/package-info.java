/**
 * <b>Connectors</b>: source integrations (Google Drive, Confluence, Jira, Slack,
 * GitHub). Syncs content <em>and</em> permissions, and tracks sync state.
 *
 * <p>Boundary: may use {@code documents}, {@code permissions}, {@code identity}
 * and {@code shared}. Must not call {@code search} or {@code answers}; it
 * publishes events instead.
 *
 * <p>Status: planned. No code yet.
 */
@ApplicationModule(displayName = "Connectors", allowedDependencies = {"documents", "permissions", "identity", "shared"})
package com.teambrain.connectors;

import org.springframework.modulith.ApplicationModule;
