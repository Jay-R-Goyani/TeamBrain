package com.teambrain.documents.internal;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("teambrain.storage")
public record StorageProperties(String endpoint, String region, String bucket, String accessKey, String secretKey) {

    @Override
    public String toString() {
        // never print credentials
        return "StorageProperties[endpoint=" + endpoint + ", region=" + region + ", bucket=" + bucket + "]";
    }
}
