package com.teambrain.indexing;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.DocumentDeletion;
import com.teambrain.documents.DocumentWrite;
import com.teambrain.documents.Documents;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.permissions.Acl;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
@Import(ConnectorTestSupport.class)
class IndexingPipelineTests {

    static final AtomicLong VERSION = new AtomicLong(1);

    @Autowired
    Documents documents;
    @Autowired
    IndexingService indexing;
    @Autowired
    Tenants tenants;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    IndexingProperties props;

    Tenant tenant;

    @BeforeEach
    void setUp() {
        tenant = ConnectorTestSupport.newTenant(tenants);
    }

    UUID write(String id, String title, byte[] content, String type, Acl acl) {
        long v = VERSION.incrementAndGet();
        documents.upsert(new DocumentWrite(tenant.id(), tenant.slug(), null, "test", id, v, title, "https://x.test/" + id,
                "page", Instant.now(), Map.of("author", "ana"), acl, content, type));
        UUID doc = docId(id);
        // the queue is filled by an event listener after commit
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> target(doc) == v);
        return doc;
    }

    UUID write(String id, String text) {
        return write(id, "Doc " + id, text.getBytes(StandardCharsets.UTF_8), "text/markdown", Acl.tenantWide(tenant.slug()));
    }

    UUID docId(String id) {
        return jdbc.sql("SELECT id FROM document WHERE tenant_id = ? AND external_id = ?").params(tenant.id(), id)
                .query(UUID.class).single();
    }

    long target(UUID doc) {
        return jdbc.sql("SELECT coalesce(max(target_version), -1) FROM document_index WHERE document_id = ?").param(doc)
                .query(Long.class).single();
    }

    Map<String, Object> state(UUID doc) {
        return jdbc.sql("SELECT * FROM document_index WHERE document_id = ?").param(doc).query().singleRow();
    }

    List<Map<String, Object>> chunks(UUID doc) {
        return jdbc.sql("""
                SELECT ordinal, chunk_key, heading, content, document_version, tenant_id, embedding_model,
                       search_tsv IS NOT NULL AS has_tsv
                FROM chunk WHERE document_id = ? ORDER BY ordinal""").param(doc).query().listOfRows();
    }

    @Test
    void newDocumentIsExtractedChunkedEmbeddedAndMarkedIndexed() {
        UUID doc = write("a", "# Travel\n\n" + "Bookings go through the travel desk. ".repeat(60)
                + "\n\n## Allowance\n\nDaily allowance is 3000 INR in metro cities.");
        indexing.drain();
        assertThat(state(doc)).containsEntry("status", "indexed").containsEntry("extractor", "text");
        var rows = chunks(doc);
        assertThat(rows).hasSizeGreaterThan(1).allSatisfy(r -> {
            assertThat(r.get("tenant_id")).isEqualTo(tenant.id());
            assertThat(r.get("embedding_model")).isEqualTo("hashing-bow-v1");
            assertThat(r.get("has_tsv")).isEqualTo(true);
        });
        assertThat(rows).extracting(r -> r.get("heading")).contains("Travel", "Travel > Allowance");
        assertThat(state(doc).get("chunk_count")).isEqualTo(rows.size());
    }

    @Test
    void updatesReplaceChunksAndReindexingTheSameVersionChangesNothing() {
        UUID doc = write("b", "First version text about expenses.");
        indexing.drain();
        var before = chunks(doc);
        write("b", "Second version, now about holidays.");
        indexing.drain();
        var after = chunks(doc);
        assertThat(after).singleElement().satisfies(r -> assertThat((String) r.get("content")).contains("holidays"));
        assertThat(after.getFirst().get("chunk_key")).isNotEqualTo(before.getFirst().get("chunk_key"));
        // idempotent: forcing the same version through again gives identical rows
        long version = (Long) after.getFirst().get("document_version");
        jdbc.sql("UPDATE document_index SET indexed_version = NULL WHERE document_id = ?").param(doc).update();
        indexing.enqueue(tenant.id(), doc, version);
        indexing.drain();
        assertThat(chunks(doc)).isEqualTo(after);
    }

    @Test
    void reindexQueuesDocumentsAlreadyIndexedAtTheirCurrentVersion() {
        UUID doc = write("r", "Text that is already indexed.");
        indexing.drain();
        var before = chunks(doc);
        assertThat(indexing.reindexAll(tenant.id())).isEqualTo(1);
        assertThat(state(doc)).containsEntry("status", "pending");
        indexing.drain();
        assertThat(state(doc)).containsEntry("status", "indexed");
        assertThat(chunks(doc)).isEqualTo(before);
    }

    @Test
    void anEditKeepsTheVectorsOfChunksThatDidNotChange() {
        String intro = "# Intro\n\n" + "The intro paragraph stays exactly the same. ".repeat(40);
        UUID doc = write("v", intro + "\n\n# Details\n\nOld details.");
        indexing.drain();
        write("v", intro + "\n\n# Details\n\nNew details.");
        while (indexing.indexOnce() > 0) {
            // index only: nothing is embedded yet
        }
        var rows = chunks(doc);
        assertThat(rows).filteredOn(r -> "Intro".equals(r.get("heading")))
                .isNotEmpty().allSatisfy(r -> assertThat(r.get("embedding_model")).isEqualTo("hashing-bow-v1"));
        assertThat(rows).filteredOn(r -> "Details".equals(r.get("heading")))
                .singleElement().satisfies(r -> assertThat(r.get("embedding_model")).isNull());
    }

    @Test
    void deletionRemovesChunksAtOnceAndPermissionChangesDontReindex() {
        UUID keep = write("c", "Kept text.");
        long keepVersion = VERSION.get();
        UUID gone = write("d", "Removed text.");
        indexing.drain();
        Object indexedAt = state(keep).get("indexed_at");
        documents.upsert(new DocumentWrite(tenant.id(), tenant.slug(), null, "test", "c", keepVersion, "Doc c",
                "https://x.test/c", "page", Instant.now(), Map.of("author", "ana"), new Acl(List.of("g:" + tenant.slug() + ":hr")),
                "Kept text.".getBytes(StandardCharsets.UTF_8), "text/markdown", true, null, Instant.now().plusSeconds(5)));
        documents.delete(new DocumentDeletion(tenant.id(), null, "test", "d", VERSION.incrementAndGet()));
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> "deleted".equals(state(gone).get("status")));
        assertThat(chunks(gone)).isEmpty();
        indexing.drain();
        assertThat(state(keep).get("indexed_at")).isEqualTo(indexedAt);
        assertThat(chunks(keep)).hasSize(1);
    }

    @Test
    void failuresAreRetriedThenParkedAndCanBeRetriedByHand() {
        UUID doc = write("e", "Broken", "%PDF-1.4 not really a pdf".getBytes(StandardCharsets.UTF_8), "application/pdf",
                Acl.tenantWide(tenant.slug()));
        for (int i = 0; i < props.maxAttempts(); i++) {
            jdbc.sql("UPDATE document_index SET next_attempt_at = now() WHERE document_id = ?").param(doc).update();
            indexing.indexOnce();
        }
        assertThat(state(doc)).containsEntry("status", "failed").containsEntry("attempts", props.maxAttempts());
        assertThat((String) state(doc).get("last_error")).contains("ExtractionException").doesNotContain("not really");
        assertThat(indexing.status(tenant.id()).recentFailures()).extracting(f -> f.documentId()).contains(doc);
        assertThat(indexing.retryFailed(tenant.id())).isEqualTo(1);
        assertThat(state(doc)).containsEntry("status", "pending").containsEntry("attempts", 0);
    }

    @Test
    void statusCountsOnlyTheRequestedTenantsChunks() {
        write("s1", "One paragraph about the status of this tenant.");
        indexing.drain();
        var other = ConnectorTestSupport.newTenant(tenants);
        assertThat(indexing.status(other.id()).chunks()).isZero();
        var mine = indexing.status(tenant.id());
        assertThat(mine.chunks()).isEqualTo(1);
        assertThat(mine.documents()).containsEntry("indexed", 1L);
    }

    @Test
    void aJobWhoseWorkerDiedOnTheLastAttemptIsParkedNotRetriedForever() {
        UUID doc = write("g", "Some text.");
        jdbc.sql("""
                UPDATE document_index SET status = 'processing', attempts = ?, locked_until = now() - interval '1 minute'
                WHERE document_id = ?""").params(props.maxAttempts(), doc).update();
        indexing.indexOnce();
        assertThat(state(doc)).containsEntry("status", "failed");
        assertThat((String) state(doc).get("last_error")).contains("abandoned");
    }

    @Test
    void unsupportedAndOversizedContentIsFindableByTitle() {
        UUID image = write("f", "Org chart", new byte[] {(byte) 0x89, 'P', 'N', 'G'}, "image/png", Acl.tenantWide(tenant.slug()));
        indexing.drain();
        assertThat(state(image)).containsEntry("status", "indexed").containsEntry("extractor", "unsupported");
        assertThat(chunks(image)).singleElement().satisfies(r -> assertThat(r.get("content")).isEqualTo("Org chart"));
        assertThat((String) state(image).get("last_error")).contains("no text");
    }
}
