/**
 * <b>Search</b>: hybrid (vector + full-text) retrieval with the permission
 * filter applied inside the retrieval query, followed by ranking and reranking.
 *
 * <p>Boundary: may use {@code permissions}, {@code documents}, {@code identity},
 * {@code shared} and {@code platform}.
 *
 * <p>Status: planned. No code yet.
 */
@ApplicationModule(displayName = "Search", allowedDependencies = {"permissions", "documents", "identity", "shared", "platform"})
package com.teambrain.search;

import org.springframework.modulith.ApplicationModule;
