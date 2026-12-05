/**
 * Request traces kept in the product for workspace admins (Admin → Requests): every step of a
 * user's request down to each model call, with timings, token counts and outcomes, never content.
 * The spans come from Micrometer Tracing ({@link com.teambrain.shared.Traces}); the same spans also
 * go to an OTLP backend (Tempo, Jaeger, ...) when one is configured.
 */
@ApplicationModule(allowedDependencies = {"shared"})
package com.teambrain.observability;

import org.springframework.modulith.ApplicationModule;
