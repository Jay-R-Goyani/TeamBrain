package com.teambrain.answers;

import java.time.Instant;
import java.util.UUID;

/**
 * A source an answer relied on: always one of the passages retrieved (and permission-checked) for
 * that answer. {@code n} matches the [S<n>] marker in the answer text.
 */
public record Citation(int n, UUID documentId, int passage, String title, String url, String source, String section,
        String snippet, String docType, Instant updatedAt) {
}
