/**
 * What sensitive-data scanning needs from documents: a document's text as indexed, and somewhere
 * to keep what the scanner found in it. System use only: nothing here checks a user's permissions,
 * so only the {@code sensitive} module may depend on it (verified by Modulith and
 * PermissionArchitectureTests). Admins see findings through {@code sensitive}, with titles only for
 * documents they can read themselves.
 */
@NamedInterface("sensitive")
package com.teambrain.documents.sensitive;

import org.springframework.modulith.NamedInterface;
