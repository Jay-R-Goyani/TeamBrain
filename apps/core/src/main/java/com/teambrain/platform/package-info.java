/**
 * <b>Platform</b>: technical foundation for the HTTP API, not a business domain.
 *
 * <p>Public API (this package): {@link com.teambrain.platform.ApiPaths}, the
 * shared API base path. Internal ({@code internal} sub-package, not accessible to
 * other modules): the foundation ping endpoint and the global error handler that
 * renders RFC 9457 problem details.
 *
 * <p>Boundary: depends on no other module.
 */
@ApplicationModule(displayName = "Platform", allowedDependencies = {})
package com.teambrain.platform;

import org.springframework.modulith.ApplicationModule;
