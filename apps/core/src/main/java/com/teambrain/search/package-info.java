/**
 * Hybrid search: keyword (PostgreSQL full text) and semantic (pgvector) retrieval through the
 * permission-aware queries of {@code documents}, fused with reciprocal rank fusion, optionally
 * reranked, then late-checked document by document before anything is returned.
 */
@ApplicationModule(allowedDependencies = {"permissions", "documents", "indexing", "identity", "shared", "platform"})
package com.teambrain.search;

import org.springframework.modulith.ApplicationModule;
