/**
 * <b>Agents</b>: catalogue of approved actions, executed only with the
 * requesting user's permissions, with an approval flow.
 *
 * <p>Boundary: may use {@code permissions}, {@code identity}, {@code shared} and
 * {@code platform}.
 *
 * <p>Status: planned. No code yet.
 */
@ApplicationModule(displayName = "Agents", allowedDependencies = {"permissions", "identity", "shared", "platform"})
package com.teambrain.agents;

import org.springframework.modulith.ApplicationModule;
