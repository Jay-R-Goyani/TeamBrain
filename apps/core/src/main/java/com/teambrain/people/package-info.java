/**
 * Finds people and experts, using only signals the caller is allowed to see.
 */
@ApplicationModule(allowedDependencies = {"permissions", "identity", "documents", "shared", "platform"})
package com.teambrain.people;

import org.springframework.modulith.ApplicationModule;
