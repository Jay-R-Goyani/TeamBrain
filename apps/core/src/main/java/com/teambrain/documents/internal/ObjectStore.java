package com.teambrain.documents.internal;

import java.net.URI;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Raw document content in S3-compatible storage (SeaweedFS locally). Keys are
 * version-specific, so writing a new version never overwrites an old one. The SDK's
 * standard retry policy handles transient failures.
 */
@Component
@EnableConfigurationProperties(StorageProperties.class)
public class ObjectStore implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ObjectStore.class);

    private final S3Client s3;
    private final String bucket;
    private volatile boolean bucketReady;

    ObjectStore(StorageProperties props) {
        if (props.accessKey() == null || props.accessKey().isBlank()) {
            log.warn("teambrain.storage.access-key is empty; object storage calls will fail until it is set");
        }
        this.bucket = props.bucket();
        this.s3 = S3Client.builder()
                .endpointOverride(URI.create(props.endpoint()))
                .region(Region.of(props.region()))
                .forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(nullToEmpty(props.accessKey()), nullToEmpty(props.secretKey()))))
                .httpClient(UrlConnectionHttpClient.create())
                .build();
    }

    public void put(String key, byte[] content, String contentType, String sha256) {
        ensureBucket();
        s3.putObject(b -> b.bucket(bucket).key(key).contentType(contentType).metadata(Map.of("sha256", sha256)),
                RequestBody.fromBytes(content));
    }

    public byte[] get(String key) {
        ResponseBytes<GetObjectResponse> bytes = s3.getObjectAsBytes(b -> b.bucket(bucket).key(key));
        return bytes.asByteArray();
    }

    public Map<String, String> metadata(String key) {
        return s3.headObject(b -> b.bucket(bucket).key(key)).metadata();
    }

    private void ensureBucket() {
        if (bucketReady) {
            return;
        }
        synchronized (this) {
            if (bucketReady) {
                return;
            }
            try {
                s3.headBucket(b -> b.bucket(bucket));
            } catch (NoSuchBucketException e) {
                createBucket();
            } catch (S3Exception e) {
                if (e.statusCode() != 404) {
                    throw e;
                }
                createBucket();
            }
            bucketReady = true;
        }
    }

    private void createBucket() {
        log.info("Creating bucket {}", bucket);
        s3.createBucket(b -> b.bucket(bucket));
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    @Override
    public void close() {
        s3.close();
    }
}
