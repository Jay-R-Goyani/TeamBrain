/**
 * <b>Indexing</b>: coordinates parsing and embedding by the Python workers and
 * writes vector and full-text index entries. Index entries inherit the source
 * document's ACL.
 *
 * <p>Boundary: may use {@code documents} and {@code shared}.
 *
 * <p>Status: planned. No code yet.
 */
@ApplicationModule(displayName = "Indexing", allowedDependencies = {"documents", "shared"})
package com.teambrain.indexing;

import org.springframework.modulith.ApplicationModule;
