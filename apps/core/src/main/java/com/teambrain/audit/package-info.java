/**
 * Append-only log of queries, answers and agent actions. Other modules feed it
 * through events.
 */
@ApplicationModule(allowedDependencies = "shared")
package com.teambrain.audit;

import org.springframework.modulith.ApplicationModule;
