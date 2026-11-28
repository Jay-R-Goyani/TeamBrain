/**
 * <b>People</b>: people and expertise search derived only from signals the
 * requesting user is authorized to see.
 *
 * <p>Boundary: may use {@code permissions}, {@code identity}, {@code documents},
 * {@code shared} and {@code platform}.
 *
 * <p>Status: planned. No code yet.
 */
@ApplicationModule(displayName = "People", allowedDependencies = {"permissions", "identity", "documents", "shared", "platform"})
package com.teambrain.people;

import org.springframework.modulith.ApplicationModule;
