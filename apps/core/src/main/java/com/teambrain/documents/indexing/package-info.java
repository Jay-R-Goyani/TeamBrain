/**
 * What the indexing pipeline needs from documents: content to index, and somewhere to put the
 * chunks. System use only: nothing here checks a user's permissions, so only the {@code indexing}
 * module may depend on it (verified by Modulith and PermissionArchitectureTests).
 */
@NamedInterface("indexing")
package com.teambrain.documents.indexing;

import org.springframework.modulith.NamedInterface;
