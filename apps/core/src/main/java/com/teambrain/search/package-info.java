/**
 * Hybrid vector + full-text search. The permission filter goes inside the query.
 */
@ApplicationModule(allowedDependencies = {"permissions", "documents", "identity", "shared", "platform"})
package com.teambrain.search;

import org.springframework.modulith.ApplicationModule;
