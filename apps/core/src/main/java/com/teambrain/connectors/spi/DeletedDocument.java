package com.teambrain.connectors.spi;

/** The source deleted (or hid) this document as of {@code version}. */
public record DeletedDocument(String externalId, long version) {
}
