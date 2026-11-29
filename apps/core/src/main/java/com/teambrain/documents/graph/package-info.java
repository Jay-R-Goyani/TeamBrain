/**
 * What knowledge-graph processing needs from documents: which documents changed since they were
 * last processed, and their text as indexed. System use only: nothing here checks a user's
 * permissions, so only the {@code graph} module may depend on it (verified by Modulith and
 * PermissionArchitectureTests). Graph reads for users go through {@code DocumentSearch}.
 */
@NamedInterface("graph")
package com.teambrain.documents.graph;

import org.springframework.modulith.NamedInterface;
