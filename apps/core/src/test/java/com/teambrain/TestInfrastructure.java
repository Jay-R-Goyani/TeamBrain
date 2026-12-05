package com.teambrain;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real Postgres, Kafka, SeaweedFS and Redis for integration tests, same images as docker-compose.
 *
 * <p>Started once per JVM and deliberately <em>not</em> registered as Spring beans: Spring would
 * stop them when the first cached test context closes, and every later context would then hang
 * on shutdown trying to reach the database. Testcontainers removes them after the JVM exits.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestInfrastructure {

    public static final String S3_ACCESS_KEY = "test-access-key";
    public static final String S3_SECRET_KEY = "test-secret-key";

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:0.8.7-pg17-bookworm").asCompatibleSubstituteFor("postgres"))
            // every cached test context keeps its own connection pool
            .withCommand("postgres", "-c", "max_connections=400");

    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.3.2"));

    static final GenericContainer<?> SEAWEEDFS = new GenericContainer<>(DockerImageName.parse("chrislusf/seaweedfs:4.54"))
            .withCommand("mini", "-dir=/data", "-admin.ui=false", "-webdav=false", "-s3.port.iceberg=0",
                    "-master.telemetry=false")
            .withEnv("AWS_ACCESS_KEY_ID", S3_ACCESS_KEY)
            .withEnv("AWS_SECRET_ACCESS_KEY", S3_SECRET_KEY)
            .withExposedPorts(8333)
            .waitingFor(Wait.forHttp("/healthz").forPort(8333));

    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:8.8.4-alpine"))
            .withExposedPorts(6379);

    static {
        Startables.deepStart(POSTGRES, KAFKA, SEAWEEDFS, REDIS).join();
    }

    @Bean
    DynamicPropertyRegistrar infrastructureProperties() {
        return registry -> {
            registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
            registry.add("spring.datasource.username", POSTGRES::getUsername);
            registry.add("spring.datasource.password", POSTGRES::getPassword);
            registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
            registry.add("teambrain.storage.endpoint",
                    () -> "http://" + SEAWEEDFS.getHost() + ":" + SEAWEEDFS.getMappedPort(8333));
            registry.add("teambrain.storage.access-key", () -> S3_ACCESS_KEY);
            registry.add("teambrain.storage.secret-key", () -> S3_SECRET_KEY);
            registry.add("spring.data.redis.host", REDIS::getHost);
            registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
            registry.add("spring.data.redis.password", () -> "");
        };
    }

    public static String kafkaBootstrapServers() {
        return KAFKA.getBootstrapServers();
    }
}
