package com.teambrain.connectors.spi;

import java.util.Optional;

/** Decrypted connector credentials, on demand. Never log what this returns. */
@FunctionalInterface
public interface SecretResolver {

    Optional<String> get(String name);
}
