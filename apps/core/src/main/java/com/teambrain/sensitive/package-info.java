/**
 * Sensitive-data findings: secrets and personal data the sensitive-data worker
 * ({@code workers/sensitive-data}) found in documents. The worker consumes {@code DocumentChanged}
 * from Kafka, reads a document's indexed text and reports findings through the internal API here
 * (role and client {@code teambrain-worker}); workspace admins read them through the admin module.
 * Only types, counts and passage numbers are stored, never the matched values. Findings never
 * change who can read a document.
 */
@ApplicationModule(allowedDependencies = {"documents", "documents::sensitive", "audit", "shared", "platform"})
package com.teambrain.sensitive;

import org.springframework.modulith.ApplicationModule;
