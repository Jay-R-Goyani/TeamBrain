/**
 * Grounded answers with citations, conversations and feedback. Intentionally can't use
 * {@code documents}: it only sees passages search already authorized, and re-checks cited
 * documents through search whenever an old answer is shown again.
 */
@ApplicationModule(allowedDependencies = {"search", "graph", "permissions", "shared", "platform"})
package com.teambrain.answers;

import org.springframework.modulith.ApplicationModule;
