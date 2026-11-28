package com.teambrain.connectors;

import com.teambrain.connectors.spi.SourceDocument;
import com.teambrain.documents.DocumentChanged;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.permissions.Acl;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;

/** Fake connector + an in-memory log of DocumentChanged events. */
@TestConfiguration(proxyBeanMethods = false)
public class ConnectorTestSupport {

    @Bean
    FakeConnectorFactory fakeConnectorFactory() {
        return new FakeConnectorFactory();
    }

    @Bean
    EventLog eventLog() {
        return new EventLog();
    }

    public static class EventLog {
        public final List<DocumentChanged> events = new CopyOnWriteArrayList<>();

        @EventListener
        void on(DocumentChanged e) {
            events.add(e);
        }

        public List<DocumentChanged> forTenant(UUID tenantId) {
            return events.stream().filter(e -> e.tenantId().equals(tenantId)).toList();
        }
    }

    public static Tenant newTenant(Tenants tenants) {
        String slug = "t" + UUID.randomUUID().toString().substring(0, 8);
        return tenants.upsert(slug, "Test " + slug);
    }

    public static SourceDocument doc(String tenant, String id, long version, String text) {
        return doc(id, version, text, Acl.tenantWide(tenant));
    }

    public static SourceDocument doc(String id, long version, String text, Acl acl) {
        return new SourceDocument(id, version, "Title " + id, "https://example.test/" + id, "page",
                Instant.parse("2026-01-01T00:00:00Z"), Map.of("k", "v"), acl, text.getBytes(StandardCharsets.UTF_8),
                "text/plain");
    }
}
