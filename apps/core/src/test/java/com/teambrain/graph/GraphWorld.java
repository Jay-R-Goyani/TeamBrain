package com.teambrain.graph;

import com.teambrain.documents.DocumentDeletion;
import com.teambrain.documents.DocumentWrite;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.IdentitySnapshot;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.Acl;
import com.teambrain.permissions.UserRef;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.awaitility.Awaitility;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Two companies for graph tests, written through the real import, document, indexing and graph
 * paths. Company A has Project Atlas (Kafka), Payment Modernization, a leadership-only Project
 * Nimbus and an HR-only document; company B has its own Project Atlas and its own Shaurya Loke.
 */
final class GraphWorld {

    static final AtomicLong VERSION = new AtomicLong(5_000_000);

    final Company a;
    final Company b;
    private final Documents documents;
    private final IndexingService indexing;
    private final GraphProcessing graph;
    private final JdbcClient jdbc;
    private final IdentityImport identity;

    GraphWorld(IdentityImport identity, Documents documents, IndexingService indexing, GraphProcessing graph,
            JdbcClient jdbc) {
        this.identity = identity;
        this.documents = documents;
        this.indexing = indexing;
        this.graph = graph;
        this.jdbc = jdbc;

        a = new Company("ga");
        a.person("Shaurya Loke", "Senior Platform Engineer", "eng", "platform");
        a.person("Yashasvi Bala", "Backend Engineer", "eng", "payments");
        a.person("Kamala Pant", "Engineering Manager", "eng", "platform");
        a.person("Lakshmi Sidhu", "Backend Engineer", "eng");
        a.person("Ekbal Garg", "Engineer", "eng");
        a.person("Nina Rao", "HR Partner", "hr");
        a.person("Isha Kapoor", "COO", "leadership");
        a.sync();
        b = new Company("gb");
        b.person("Shaurya Loke", "Data Engineer", "eng");
        b.person("Bea Rao", "Engineer", "eng");
        b.sync();

        a.write("atlas-arch", "Project Atlas — Event Pipeline Architecture", "technical_doc", "kamala", Map.of(
                "project", "Project Atlas"), """
                ## Design

                Producers write to a PostgreSQL outbox; a relay publishes to Kafka. Consumers are Spring Boot services.

                ## Owners

                - Event pipeline owner: Shaurya Loke
                - Team: Platform""", "eng");
        a.write("atlas-12", "ATLAS-12: Load test Kafka consumers at 5x peak", "ticket", "kamala", Map.of(
                "project", "Project Atlas", "key", "ATLAS-12", "assignee", a.email("shaurya"), "reporter", a.email("kamala")),
                "Run the sale-day profile at 5x against the order-events consumers; record Kafka consumer lag.", "eng");
        a.write("atlas-chat", "#project-atlas: consumer lag after the sale", "chat_thread", "shaurya", Map.of(
                "channel", "project-atlas"), """
                **Shaurya Loke**: Kafka consumer lag is back to zero; the hot partitions are keyed by order id now.
                **Yashasvi Bala**: Kafka retries are in too: three attempts, then the dead-letter topic. cc Lakshmi Sidhu
                **Ekbal Garg**: One day we could run the consumers on Kubernetes, but not this quarter.""", "eng");
        a.write("payments", "Payment Modernization — design", "technical_doc", "yashasvi", Map.of(
                "project", "Payment Modernization"), """
                Payment events go through Kafka; the ledger service is Java on Spring Boot with Redis for idempotency keys.

                ## Owners

                - Owner: Yashasvi Bala""", "eng");
        a.write("nimbus", "Project Nimbus — acquisition model", "technical_doc", "isha", Map.of("project", "Project Nimbus"),
                """
                The acquisition model runs in Snowflake.

                Owner: Isha Kapoor""", "leadership");
        a.write("salaries", "Salary bands", "policy", "nina", Map.of(), "Band L5 is paid more than band L4.", "hr");
        b.write("atlas", "Project Atlas — notes", "technical_doc", "shaurya", Map.of("project", "Project Atlas"),
                "Atlas keeps customer profiles in MongoDB.", "all");
        settle();
    }

    /** Waits for the change events to queue every current version, then runs indexing and graph extraction. */
    void settle() {
        Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> jdbc.sql("""
                SELECT count(*) FROM document d WHERE d.tenant_id IN (?, ?) AND d.deleted_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM document_index i WHERE i.document_id = d.id
                                  AND i.target_version >= d.source_version)""")
                .params(a.id, b.id).query(Long.class).single() == 0);
        indexing.drain();
        graph.drain();
    }

    final class Company {
        final String slug;
        UUID id;
        final Map<String, IdentitySnapshot.User> users = new LinkedHashMap<>();
        final Map<String, String> groups = new LinkedHashMap<>();
        final List<IdentitySnapshot.Membership> memberships = new ArrayList<>();
        final Map<String, Long> versions = new LinkedHashMap<>();

        Company(String prefix) {
            this.slug = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        }

        void person(String name, String title, String... groupKeys) {
            UUID id = UUID.randomUUID();
            String first = name.split(" ")[0].toLowerCase();
            String email = first + "." + name.split(" ")[1].toLowerCase() + "@" + slug + ".test";
            users.put(first, new IdentitySnapshot.User(id, email, name, id.toString(), Map.of("title", title)));
            for (String g : groupKeys) {
                groups.putIfAbsent(g, Character.toUpperCase(g.charAt(0)) + g.substring(1));
                memberships.add(IdentitySnapshot.Membership.user(g, email));
            }
        }

        void sync() {
            var groupRows = groups.entrySet().stream()
                    .map(e -> new IdentitySnapshot.Group(UUID.randomUUID(), e.getKey(), e.getValue(), null, null)).toList();
            id = identity.importSnapshot(slug, slug, new IdentitySnapshot(List.copyOf(users.values()), groupRows,
                    List.copyOf(memberships))).tenant().id();
        }

        String email(String first) {
            return users.get(first).email();
        }

        UserRef ref(String first) {
            return new UserRef(id, users.get(first).id());
        }

        UUID write(String externalId, String title, String type, String author, Map<String, Object> metadata, String text,
                String... groupKeys) {
            long v = VERSION.incrementAndGet();
            versions.put(externalId, v);
            var meta = new LinkedHashMap<String, Object>(metadata);
            meta.put("author", email(author));
            documents.upsert(new DocumentWrite(id, slug, null, "kayzen", externalId, v, title,
                    "https://src.test/" + externalId, type, Instant.now(), meta, acl(groupKeys),
                    text.getBytes(StandardCharsets.UTF_8), "text/markdown"));
            return doc(externalId);
        }

        /** Only the ACL changes (same version), as a permission sync does. */
        void share(String externalId, String... groupKeys) {
            var row = jdbc.sql("SELECT title, doc_type FROM document WHERE tenant_id = ? AND external_id = ?")
                    .params(id, externalId).query().singleRow();
            documents.upsert(new DocumentWrite(id, slug, null, "kayzen", externalId, versions.get(externalId),
                    (String) row.get("title"), null, (String) row.get("doc_type"), Instant.now(), Map.of(), acl(groupKeys),
                    new byte[0], "text/plain", true, null, Instant.now().plusSeconds(1)));
        }

        void delete(String externalId) {
            documents.delete(new DocumentDeletion(id, null, "kayzen", externalId, VERSION.incrementAndGet()));
        }

        UUID doc(String externalId) {
            return jdbc.sql("SELECT id FROM document WHERE tenant_id = ? AND external_id = ?").params(id, externalId)
                    .query(UUID.class).single();
        }

        private Acl acl(String... groupKeys) {
            var principals = new ArrayList<String>();
            for (String g : groupKeys) {
                principals.add(g.equals("all") ? "t:" + slug + ":all" : "g:" + slug + ":" + g);
            }
            return new Acl(principals);
        }
    }
}
