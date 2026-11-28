/**
 * <b>Permissions</b>: the ACL model, permission sync state, and the single
 * authorization API. This is the <em>only</em> module that decides whether a
 * principal may see a document; every read path must go through it.
 *
 * <p>Boundary: may use {@code identity} and {@code shared}.
 *
 * <p>Status: planned. No code yet (M2).
 */
@ApplicationModule(displayName = "Permissions", allowedDependencies = {"identity", "shared"})
package com.teambrain.permissions;

import org.springframework.modulith.ApplicationModule;
