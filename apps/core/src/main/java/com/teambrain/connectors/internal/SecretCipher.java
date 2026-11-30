package com.teambrain.connectors.internal;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * AES-256-GCM for connector credentials. Each value gets a random 96-bit nonce, and the
 * connector id + secret name are bound in as associated data, so a ciphertext copied onto
 * another row won't decrypt.
 *
 * <p>The key comes from {@code TEAMBRAIN_SECRETS_KEY}. Locally that's a value in .env; a real
 * deployment would use a KMS/secret manager instead. Rotation: set a new key and id, and move the
 * old pair to {@code TEAMBRAIN_SECRETS_PREVIOUS_KEYS} ("id=base64"); old values still decrypt and
 * {@link SecretStore} re-encrypts them with the new key when they are next read.
 */
@Component
public class SecretCipher {

    public record Encrypted(String keyId, byte[] nonce, byte[] ciphertext) {
    }

    private final SecureRandom random = new SecureRandom();
    private final SecretsProperties props;
    private final SecretKeySpec key;
    private final Map<String, SecretKeySpec> previous;

    SecretCipher(SecretsProperties props) {
        this.props = props;
        this.key = parse(props.key());
        this.previous = parseRing(props.previousKeys(), props.keyId());
    }

    public Encrypted encrypt(String aad, String plaintext) {
        requireKey();
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            return new Encrypted(props.keyId(), nonce, c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("encryption failed", e);
        }
    }

    public String decrypt(String aad, Encrypted value) {
        requireKey();
        SecretKeySpec k = value.keyId().equals(props.keyId()) ? key : previous.get(value.keyId());
        if (k == null) {
            throw new IllegalStateException("secret was encrypted with key '" + value.keyId()
                    + "' but the configured key is '" + props.keyId() + "' and no previous key has that id");
        }
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(128, value.nonce()));
            c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            return new String(c.doFinal(value.ciphertext()), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            // don't include anything about the value itself
            throw new IllegalStateException("could not decrypt connector secret (wrong key or tampered data)");
        }
    }

    public boolean configured() {
        return key != null;
    }

    /** True when the value was written with an older key and should be re-encrypted. */
    public boolean stale(Encrypted value) {
        return key != null && !value.keyId().equals(props.keyId());
    }

    private void requireKey() {
        if (key == null) {
            throw new IllegalStateException("TEAMBRAIN_SECRETS_KEY is not set (32 bytes, base64); see .env.example");
        }
    }

    private static Map<String, SecretKeySpec> parseRing(String ring, String activeId) {
        Map<String, SecretKeySpec> keys = new HashMap<>();
        if (ring == null || ring.isBlank()) {
            return Map.of();
        }
        for (String entry : ring.split(",")) {
            int eq = entry.indexOf('=');
            if (eq <= 0) {
                throw new IllegalStateException("TEAMBRAIN_SECRETS_PREVIOUS_KEYS entries look like id=base64");
            }
            String id = entry.substring(0, eq).trim();
            if (id.equals(activeId)) {
                throw new IllegalStateException("previous key id '" + id + "' is also the active key id");
            }
            keys.put(id, parse(entry.substring(eq + 1)));
        }
        return Map.copyOf(keys);
    }

    private static SecretKeySpec parse(String base64) {
        if (base64 == null || base64.isBlank()) {
            return null;
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("TEAMBRAIN_SECRETS_KEY is not valid base64");
        }
        if (bytes.length != 32) {
            throw new IllegalStateException("TEAMBRAIN_SECRETS_KEY must decode to 32 bytes, got " + bytes.length);
        }
        return new SecretKeySpec(bytes, "AES");
    }
}
