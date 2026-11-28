/**
 * <b>Shared</b>: small, dependency-free types used across modules (identifiers,
 * time, error primitives). Kept deliberately thin.
 *
 * <p>Boundary: depends on no other module. Anything with business meaning belongs
 * in its owning module, not here.
 *
 * <p>Status: planned. No types yet (M1-C).
 */
@ApplicationModule(displayName = "Shared kernel", allowedDependencies = {})
package com.teambrain.shared;

import org.springframework.modulith.ApplicationModule;
