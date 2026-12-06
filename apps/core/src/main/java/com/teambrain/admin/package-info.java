/**
 * Admin APIs: connector setup, policies, sync status. Nothing should depend on this.
 */
@ApplicationModule(allowedDependencies = {"connectors", "connectors::spi", "documents", "indexing", "graph", "agents", "answers", "permissions", "audit", "identity", "shared", "platform", "observability", "sensitive"})
package com.teambrain.admin;

import org.springframework.modulith.ApplicationModule;
