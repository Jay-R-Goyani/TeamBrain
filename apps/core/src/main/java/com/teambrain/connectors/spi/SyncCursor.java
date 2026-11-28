package com.teambrain.connectors.spi;

/**
 * Where a sync got to, in a format only the connector understands (often small JSON). Stored
 * as-is after every page and handed back on the next call. {@link #START} means "from the
 * beginning".
 */
public record SyncCursor(String value) {

    public static final SyncCursor START = new SyncCursor(null);

    public boolean isStart() {
        return value == null;
    }
}
