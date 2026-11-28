package com.teambrain.connectors.spi;

import java.util.Optional;

// Decrypted secrets and refreshed OAuth tokens. Never log what this returns.
public interface Credentials extends SecretResolver {

    /** Refreshed if it expires within a minute; AUTH error if the grant was revoked. */
    String accessToken() throws ConnectorException;

    /** The API rejected the token (401): refresh on the next call. */
    void invalidateAccessToken();

    static Credentials ofSecrets(SecretResolver secrets) {
        return new Credentials() {
            @Override
            public Optional<String> get(String name) {
                return secrets.get(name);
            }

            @Override
            public String accessToken() throws ConnectorException {
                throw ConnectorException.auth("this connector has no OAuth authorization");
            }

            @Override
            public void invalidateAccessToken() {
            }
        };
    }
}
