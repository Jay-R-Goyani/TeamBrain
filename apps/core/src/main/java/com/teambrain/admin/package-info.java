/**
 * <b>Admin</b>: admin-facing APIs for connector configuration, policies and
 * sync health.
 *
 * <p>Boundary: may use {@code connectors}, {@code permissions}, {@code audit},
 * {@code identity}, {@code shared} and {@code platform}. No module may depend on
 * {@code admin}.
 *
 * <p>Status: planned. No code yet.
 */
@ApplicationModule(displayName = "Admin", allowedDependencies = {"connectors", "permissions", "audit", "identity", "shared", "platform"})
package com.teambrain.admin;

import org.springframework.modulith.ApplicationModule;
