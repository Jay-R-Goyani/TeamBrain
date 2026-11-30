package com.teambrain.connectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.connectors.internal.SecretCipher;
import com.teambrain.connectors.internal.SecretsProperties;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SecretCipherTests {

    static SecretCipher cipher(String keyId, String key) throws Exception {
        Constructor<SecretCipher> c = SecretCipher.class.getDeclaredConstructor(SecretsProperties.class);
        c.setAccessible(true);
        return c.newInstance(new SecretsProperties(keyId, key));
    }

    static final String KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

    @Test
    void roundTripsAndUsesAFreshNonceEachTime() throws Exception {
        var c = cipher("k1", KEY);
        var a = c.encrypt("conn:token", "hunter2");
        var b = c.encrypt("conn:token", "hunter2");
        assertThat(a.nonce()).isNotEqualTo(b.nonce());
        assertThat(new String(a.ciphertext(), StandardCharsets.ISO_8859_1)).doesNotContain("hunter2");
        assertThat(c.decrypt("conn:token", a)).isEqualTo("hunter2");
    }

    @Test
    void ciphertextIsBoundToItsRow() throws Exception {
        var c = cipher("k1", KEY);
        var enc = c.encrypt("conn-a:token", "hunter2");
        assertThatThrownBy(() -> c.decrypt("conn-b:token", enc)).isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("hunter2");
    }

    @Test
    void wrongKeyIdIsReported() throws Exception {
        var enc = cipher("k1", KEY).encrypt("x", "v");
        assertThatThrownBy(() -> cipher("k2", KEY).decrypt("x", enc)).hasMessageContaining("k1");
    }

    static final String NEW_KEY = "ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=";

    @Test
    void afterARotationOldValuesStillDecryptAndAreMarkedForReEncryption() throws Exception {
        var old = cipher("k1", KEY).encrypt("conn:token", "hunter2");
        Constructor<SecretCipher> c = SecretCipher.class.getDeclaredConstructor(SecretsProperties.class);
        c.setAccessible(true);
        var rotated = c.newInstance(new SecretsProperties("k2", NEW_KEY, "k1=" + KEY));
        assertThat(rotated.stale(old)).isTrue();
        assertThat(rotated.decrypt("conn:token", old)).isEqualTo("hunter2");
        var fresh = rotated.encrypt("conn:token", "hunter2");
        assertThat(fresh.keyId()).isEqualTo("k2");
        assertThat(rotated.stale(fresh)).isFalse();
        // the active id can't also be a previous one
        assertThatThrownBy(() -> c.newInstance(new SecretsProperties("k1", KEY, "k1=" + KEY)))
                .rootCause().hasMessageContaining("active key id");
        assertThat(new SecretsProperties("k2", NEW_KEY, "k1=" + KEY).toString()).doesNotContain(KEY);
    }

    @Test
    void missingOrBadKey() throws Exception {
        assertThat(cipher("k", "").configured()).isFalse();
        assertThatThrownBy(() -> cipher("k", "").encrypt("x", "v")).hasMessageContaining("TEAMBRAIN_SECRETS_KEY");
        assertThatThrownBy(() -> cipher("k", "c2hvcnQ=")).rootCause().hasMessageContaining("32 bytes");
    }

    @Test
    void propertiesNeverPrintTheKey() {
        assertThat(new SecretsProperties("k1", KEY).toString()).doesNotContain(KEY);
    }
}
