package com.teambrain.connectors.internal;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("teambrain.secrets")
public record SecretsProperties(String keyId, String key) {

    @Override
    public String toString() {
        return "SecretsProperties[keyId=" + keyId + ", key=" + (key == null || key.isBlank() ? "<unset>" : "<set>") + "]";
    }
}
