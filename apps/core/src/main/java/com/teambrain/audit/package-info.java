/**
 * Append-only log of security-relevant changes (identity links, user status, revocations,
 * cross-tenant attempts) and later queries, answers and agent actions. Other modules feed it
 * through events.
 */
@ApplicationModule(allowedDependencies = {"identity", "permissions", "shared"})
package com.teambrain.audit;

import org.springframework.modulith.ApplicationModule;
