/**
 * <b>Documents</b>: canonical document and chunk model, object-storage
 * references, and document lifecycle (create / update / delete).
 *
 * <p>Boundary: may use {@code shared} only. It does not decide visibility; that
 * is the job of {@code permissions}.
 *
 * <p>Status: planned. No code yet.
 */
@ApplicationModule(displayName = "Documents", allowedDependencies = {"shared"})
package com.teambrain.documents;

import org.springframework.modulith.ApplicationModule;
