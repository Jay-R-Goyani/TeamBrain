/**
 * Documents and their content in object storage. Stores the ACL a connector provides but
 * doesn't decide visibility, that's {@code permissions}.
 */
@ApplicationModule(allowedDependencies = {"permissions", "shared"})
package com.teambrain.documents;

import org.springframework.modulith.ApplicationModule;
