package com.teambrain.connectors.internal;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * The active key ({@code keyId}, {@code key}) encrypts; {@code previousKeys} ("id=base64,id=base64")
 * only decrypts values written before a rotation, which are then re-encrypted with the active key.
 */
@ConfigurationProperties("teambrain.secrets")
public record SecretsProperties(String keyId, String key, String previousKeys) {

    @ConstructorBinding
    public SecretsProperties {
    }

    public SecretsProperties(String keyId, String key) {
        this(keyId, key, null);
    }

    @Override
    public String toString() {
        return "SecretsProperties[keyId=" + keyId + ", key=" + (key == null || key.isBlank() ? "<unset>" : "<set>")
                + ", previousKeys=" + (previousKeys == null || previousKeys.isBlank() ? "<none>" : "<set>") + "]";
    }
}
