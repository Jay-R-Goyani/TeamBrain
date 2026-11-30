package com.teambrain.connectors.internal;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

// Encrypted connector_secret rows. AAD is "<connector>:<name>" so a row can't be copied elsewhere.
@Component
public class SecretStore {

    private final JdbcClient jdbc;
    private final SecretCipher cipher;

    SecretStore(JdbcClient jdbc, SecretCipher cipher) {
        this.jdbc = jdbc;
        this.cipher = cipher;
    }

    public Optional<String> get(UUID connectorId, String name) {
        return jdbc.sql("SELECT key_id, nonce, ciphertext FROM connector_secret WHERE connector_id = ? AND name = ?")
                .params(connectorId, name)
                .query((rs, n) -> new SecretCipher.Encrypted(rs.getString(1), rs.getBytes(2), rs.getBytes(3)))
                .optional()
                .map(enc -> {
                    String value = cipher.decrypt(connectorId + ":" + name, enc);
                    if (cipher.stale(enc)) {
                        // key rotation: from now on this value is under the active key
                        put(connectorId, name, value);
                    }
                    return value;
                });
    }

    public void put(UUID connectorId, String name, String value) {
        var enc = cipher.encrypt(connectorId + ":" + name, value);
        jdbc.sql("""
                INSERT INTO connector_secret (connector_id, tenant_id, name, key_id, nonce, ciphertext)
                SELECT id, tenant_id, ?, ?, ?, ? FROM connector WHERE id = ?
                ON CONFLICT (connector_id, name) DO UPDATE SET key_id = EXCLUDED.key_id, nonce = EXCLUDED.nonce,
                    ciphertext = EXCLUDED.ciphertext, updated_at = now()
                """).params(name, enc.keyId(), enc.nonce(), enc.ciphertext(), connectorId).update();
    }

    public void delete(UUID connectorId, String name) {
        jdbc.sql("DELETE FROM connector_secret WHERE connector_id = ? AND name = ?").params(connectorId, name).update();
    }

    public List<String> names(UUID connectorId) {
        return jdbc.sql("SELECT name FROM connector_secret WHERE connector_id = ? ORDER BY name").param(connectorId)
                .query(String.class).list();
    }

    public boolean configured() {
        return cipher.configured();
    }
}
