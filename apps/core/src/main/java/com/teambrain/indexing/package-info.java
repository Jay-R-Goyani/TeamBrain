/**
 * The indexing pipeline: document changes are queued, content is extracted (Apache Tika), cut
 * into chunks and embedded, and the chunks are stored through {@code documents::indexing}. The
 * pipeline never decides who can read anything: search joins each chunk to its document's live
 * ACL.
 */
@ApplicationModule(allowedDependencies = {"documents", "documents::indexing", "shared"})
package com.teambrain.indexing;

import org.springframework.modulith.ApplicationModule;
