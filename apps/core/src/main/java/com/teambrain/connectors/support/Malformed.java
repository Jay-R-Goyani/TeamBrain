package com.teambrain.connectors.support;

import java.io.UncheckedIOException;
import java.util.List;
import org.slf4j.Logger;

/**
 * One malformed item (a date that doesn't parse, a field that's missing) must not stop a whole
 * connector: the item is skipped, counted and logged, and the rest of the page goes through.
 * Connectors catch RuntimeException around the mapping of one item and call {@link #skip}.
 * I/O problems are not malformed data: they are rethrown so the page is retried.
 */
public final class Malformed {

    private Malformed() {
    }

    /**
     * Records a skipped item, or rethrows {@code e} if it isn't about the item's data. The log line
     * names the item and the exception type only: messages can quote the item's content.
     */
    public static void skip(Logger log, String source, String externalId, RuntimeException e, List<String> skipped) {
        if (e instanceof UncheckedIOException) {
            throw e;
        }
        skipped.add(externalId == null || externalId.isBlank() ? "" : externalId);
        log.warn("Skipping malformed {} item {}: {}", source, externalId == null || externalId.isBlank() ? "(no id)"
                : externalId, e.getClass().getSimpleName());
    }
}
