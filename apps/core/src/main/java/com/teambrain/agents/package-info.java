/**
 * Approved actions that run with the requesting user's permissions.
 */
@ApplicationModule(allowedDependencies = {"permissions", "identity", "shared", "platform"})
package com.teambrain.agents;

import org.springframework.modulith.ApplicationModule;
