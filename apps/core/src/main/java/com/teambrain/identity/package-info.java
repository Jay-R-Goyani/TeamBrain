/**
 * <b>Identity</b>: maps authenticated users to TeamBrain principals; resolves
 * groups and the user's identities in each source system (Google, Atlassian,
 * Slack, GitHub).
 *
 * <p>Boundary: may use {@code shared} only.
 *
 * <p>Status: planned. No code yet; authentication arrives in M2.
 */
@ApplicationModule(displayName = "Identity", allowedDependencies = {"shared"})
package com.teambrain.identity;

import org.springframework.modulith.ApplicationModule;
