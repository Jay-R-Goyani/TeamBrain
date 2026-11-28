/**
 * Generates answers with citations from search results.
 * Intentionally can't use {@code documents}: it only sees what search already
 * authorized.
 */
@ApplicationModule(allowedDependencies = {"search", "permissions", "shared", "platform"})
package com.teambrain.answers;

import org.springframework.modulith.ApplicationModule;
