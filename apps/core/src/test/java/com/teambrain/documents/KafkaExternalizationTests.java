package com.teambrain.documents;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.TestInfrastructure;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.permissions.Acl;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** DocumentChanged goes through the outbox (event_publication) to the connector.changes topic. */
@IntegrationTest
@Import(ConnectorTestSupport.class)
class KafkaExternalizationTests {

    @Autowired
    Documents documents;

    @Autowired
    Tenants tenants;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JsonMapper json;

    @Test
    void changesArePublishedToKafkaKeyedByDocumentIdentity() {
        var tenant = ConnectorTestSupport.newTenant(tenants);
        documents.upsert(write(tenant, 1, "one"));
        documents.upsert(write(tenant, 1, "one"));   // stale: no event
        documents.upsert(write(tenant, 2, "two"));
        String key = tenant.id() + ":kafka-test:doc-1";

        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        try (var consumer = consumer()) {
            consumer.subscribe(List.of(DocumentChanged.TOPIC));
            Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(r -> {
                    if (key.equals(r.key())) {
                        records.add(r);
                    }
                });
                return records.size() >= 2;
            });
        }

        assertThat(records).hasSize(2);
        JsonNode first = json.readTree(records.get(0).value());
        assertThat(first.get("change").asString()).isEqualTo("CREATED");
        assertThat(first.get("tenantId").asString()).isEqualTo(tenant.id().toString());
        assertThat(first.get("sourceVersion").asLong()).isEqualTo(1);
        assertThat(json.readTree(records.get(1).value()).get("change").asString()).isEqualTo("UPDATED");
        // same key, so same partition: per-document order is preserved
        assertThat(records.get(0).partition()).isEqualTo(records.get(1).partition());

        // the outbox entries are marked complete once Kafka acknowledged them
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql("""
                SELECT count(*) FROM event_publication
                WHERE serialized_event LIKE ? AND completion_date IS NULL
                """).param("%" + tenant.id() + "%").query(Long.class).single() == 0);
    }

    private DocumentWrite write(Tenant tenant, long version, String text) {
        return new DocumentWrite(tenant.id(), tenant.slug(), null, "kafka-test", "doc-1", version, "T", null, null,
                null, Map.of(), Acl.tenantWide(tenant.slug()), text.getBytes(StandardCharsets.UTF_8), null);
    }

    private static KafkaConsumer<String, String> consumer() {
        var props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, TestInfrastructure.kafkaBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + System.nanoTime());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        return new KafkaConsumer<>(props);
    }
}
