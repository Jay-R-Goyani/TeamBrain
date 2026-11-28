/**
 * Sends documents to the Python workers for parsing/embedding and stores the
 * resulting index entries (which keep the document's ACL).
 */
@ApplicationModule(allowedDependencies = {"documents", "shared"})
package com.teambrain.indexing;

import org.springframework.modulith.ApplicationModule;
