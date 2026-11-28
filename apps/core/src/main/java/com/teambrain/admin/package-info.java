/**
 * Admin APIs: connector setup, policies, sync status. Nothing should depend on this.
 */
@ApplicationModule(allowedDependencies = {"connectors", "connectors::spi", "permissions", "audit", "identity", "shared", "platform"})
package com.teambrain.admin;

import org.springframework.modulith.ApplicationModule;
