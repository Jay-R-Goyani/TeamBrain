package com.teambrain.sensitive;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.AdminTokens;
import com.teambrain.IntegrationTest;
import com.teambrain.documents.DocumentDeletion;
import com.teambrain.documents.DocumentWrite;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.Users;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.Acl;
import com.teambrain.permissions.PermissionFixtures;
import com.teambrain.permissions.PermissionFixtures.TestTenant;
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
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * The sensitive-data worker's internal API and the workspace admin's view of its findings: only the
 * worker client gets in, tenants stay apart, text is served only once indexed, reports are
 * idempotent and never go backwards, and findings leave with their document.
 */
@IntegrationTest
@AutoConfigureMockMvc
class SensitiveFindingsApiTests {

    static final AtomicLong VERSIONS = new AtomicLong(1_000);

    @Autowired
    MockMvcTester mvc;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    IdentityImport identityImport;
    @Autowired
    SourceIdentities sourceIdentities;
    @Autowired
    Users users;
    @Autowired
    Documents documents;
    @Autowired
    IndexingService indexing;

    TestTenant a;
    TestTenant b;

    @BeforeEach
    void setUp() {
        var fixtures = new PermissionFixtures(jdbc, identityImport, sourceIdentities, users, documents);
        a = fixtures.tenant("sa");
        a.user("olga");
        a.user("emil");
        a.sync();
        b = fixtures.tenant("sb");
        b.user("bob");
        b.sync();
    }

    // --- helpers ------------------------------------------------------------------------------

    record Written(UUID id, long version) {
    }

    Written write(TestTenant t, String externalId, String text, String... principals) {
        long v = VERSIONS.incrementAndGet();
        documents.upsert(new DocumentWrite(t.id, t.slug, null, "test", externalId, v, "Doc " + externalId,
                "https://x.test/" + externalId, "page", Instant.now(), Map.of(), new Acl(List.of(principals)),
                text.getBytes(StandardCharsets.UTF_8), "text/markdown"));
        UUID id = jdbc.sql("SELECT id FROM document WHERE tenant_id = ? AND source = 'test' AND external_id = ?")
                .params(t.id, externalId).query(UUID.class).single();
        // the indexing queue is filled by a listener after commit
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql(
                "SELECT coalesce(max(target_version), -1) FROM document_index WHERE document_id = ?").param(id)
                .query(Long.class).single() == v);
        return new Written(id, v);
    }

    Written indexed(TestTenant t, String externalId, String text, String... principals) {
        var doc = write(t, externalId, text, principals);
        indexing.drain();
        return doc;
    }

    MvcTestResult getText(RequestPostProcessor token, UUID tenant, UUID doc, long version) {
        var req = mvc.get().uri("/api/v1/internal/documents/{id}/text?tenantId={t}&version={v}", doc, tenant, version);
        return (token == null ? req : req.with(token)).exchange();
    }

    MvcTestResult report(RequestPostProcessor token, UUID tenant, UUID doc, long version, String findingsJson) {
        var req = mvc.put().uri("/api/v1/internal/documents/{id}/sensitive-findings", doc)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"tenantId": "%s", "sourceVersion": %d, "scanner": "sensitive-data/test", "findings": %s}"""
                        .formatted(tenant, version, findingsJson));
        return (token == null ? req : req.with(token)).exchange();
    }

    static final String AWS_KEY_FINDING = """
            [{"type": "aws_access_key_id", "category": "secret", "severity": "high", "count": 2, "passages": [3, 0, 3],
              "inTitle": false}]""";

    static final String CARD_FINDING = """
            [{"type": "credit_card", "category": "pii", "severity": "medium", "count": 1, "passages": [1],
              "inTitle": true}]""";

    List<Map<String, Object>> findings(UUID doc) {
        return jdbc.sql("SELECT * FROM sensitive_finding WHERE document_id = ? ORDER BY finding_type").param(doc)
                .query().listOfRows();
    }

    long scans(UUID doc) {
        return jdbc.sql("SELECT count(*) FROM sensitive_scan WHERE document_id = ?").param(doc).query(Long.class).single();
    }

    RequestPostProcessor workspaceAdmin(TestTenant t, String name) {
        return AdminTokens.workspaceAdmin(t.slug, t.ref(name).userId().toString());
    }

    // --- authentication -----------------------------------------------------------------------

    @Test
    void onlyTheWorkerClientWithTheWorkerRoleGetsIn() {
        var doc = indexed(a, "auth", "Nothing secret here.", a.all());
        List<RequestPostProcessor> refused = List.of(
                AdminTokens.employee(a.slug, a.ref("olga").userId().toString()),
                workspaceAdmin(a, "olga"),
                AdminTokens.admin(),
                AdminTokens.adminRoleFromAnotherClient(),
                // the role alone, in a token of the web client, isn't enough
                AdminTokens.workerRoleFromAnotherClient(),
                AdminTokens.user());
        for (var token : refused) {
            assertThat(getText(token, a.id, doc.id(), doc.version())).hasStatus(HttpStatus.FORBIDDEN);
            assertThat(report(token, a.id, doc.id(), doc.version(), "[]")).hasStatus(HttpStatus.FORBIDDEN);
        }
        assertThat(getText(null, a.id, doc.id(), doc.version())).hasStatus(HttpStatus.UNAUTHORIZED);
        assertThat(report(null, a.id, doc.id(), doc.version(), "[]")).hasStatus(HttpStatus.UNAUTHORIZED);
        assertThat(scans(doc.id())).isZero();

        assertThat(getText(AdminTokens.worker(), a.id, doc.id(), doc.version())).hasStatusOk();
        assertThat(report(AdminTokens.worker(), a.id, doc.id(), doc.version(), "[]")).hasStatusOk();
        assertThat(scans(doc.id())).isOne();
    }

    @Test
    void theWorkerTokenOpensNothingElse() {
        // no user behind it, no workspace admin role, no platform admin client
        assertThat(mvc.get().uri("/api/v1/search?q=secret").with(AdminTokens.worker()).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/workspace/sensitive-findings").with(AdminTokens.worker()).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/admin/connectors").with(AdminTokens.worker()).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
    }

    // --- reading text -------------------------------------------------------------------------

    @Test
    void textIsServedOnlyOnceIndexedAtTheAskedVersion() {
        var doc = write(a, "timing", "# Setup\n\nThe deploy key lives in the vault.", a.all());
        // stored and announced on Kafka, but not indexed yet: come back later
        var early = getText(AdminTokens.worker(), a.id, doc.id(), doc.version());
        assertThat(early).hasStatus(HttpStatus.CONFLICT);
        assertThat(early).headers().hasValue("Retry-After", "10");

        indexing.drain();
        var ready = getText(AdminTokens.worker(), a.id, doc.id(), doc.version());
        assertThat(ready).hasStatusOk();
        assertThat(ready).bodyJson().extractingPath("$.sourceVersion").isEqualTo((int) doc.version());
        assertThat(ready).bodyJson().extractingPath("$.title").isEqualTo("Doc timing");
        assertThat(ready).bodyJson().extractingPath("$.passages[0].ordinal").isEqualTo(0);
        assertThat(ready).bodyJson().extractingPath("$.passages[0].content").asString().contains("deploy key");

        // a new version: its text isn't there until it's indexed; the old text doesn't count
        var updated = write(a, "timing", "# Setup\n\nThe deploy key moved to the new vault.", a.all());
        assertThat(getText(AdminTokens.worker(), a.id, doc.id(), updated.version())).hasStatus(HttpStatus.CONFLICT);
        indexing.drain();
        assertThat(getText(AdminTokens.worker(), a.id, doc.id(), updated.version())).bodyJson()
                .extractingPath("$.sourceVersion").isEqualTo((int) updated.version());
    }

    @Test
    void readingTextIsAudited() {
        var doc = indexed(a, "audited", "Quarterly numbers.", a.all());
        assertThat(getText(AdminTokens.worker(), a.id, doc.id(), doc.version())).hasStatusOk();
        var events = jdbc.sql("""
                SELECT actor, subject_id, details->>'version' AS version FROM audit_event
                WHERE tenant_id = ? AND action = 'sensitive.text_read'""").param(a.id).query().listOfRows();
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.get("actor")).isEqualTo("service:teambrain-worker");
            assertThat(e.get("subject_id")).isEqualTo(doc.id().toString());
            assertThat(e.get("version")).isEqualTo(String.valueOf(doc.version()));
        });
        // workspace admins find them under their own category, not burying everything else
        var trail = "/api/v1/workspace/audit?category=";
        assertThat(mvc.get().uri(trail + "scanner").with(workspaceAdmin(a, "olga")).exchange()).bodyJson()
                .extractingPath("$[*].action").asArray().containsExactly("sensitive.text_read");
        for (String category : List.of("all", "security")) {
            assertThat(mvc.get().uri(trail + category).with(workspaceAdmin(a, "olga")).exchange()).bodyJson()
                    .extractingPath("$[*].action").asArray().doesNotContain("sensitive.text_read");
        }
        // and another workspace's admin sees none of them
        assertThat(mvc.get().uri(trail + "scanner").with(workspaceAdmin(b, "bob")).exchange()).bodyJson()
                .extractingPath("$").asArray().isEmpty();
    }

    @Test
    void failedIndexingMeansNoTextToScan() {
        var doc = write(a, "broken", "Text that never got indexed.", a.all());
        jdbc.sql("UPDATE document_index SET status = 'failed', last_error = 'test' WHERE document_id = ?")
                .param(doc.id()).update();
        assertThat(getText(AdminTokens.worker(), a.id, doc.id(), doc.version()))
                .hasStatus(HttpStatus.UNPROCESSABLE_CONTENT);
    }

    @Test
    void unknownAndDeletedDocumentsAreNotFound() {
        assertThat(getText(AdminTokens.worker(), a.id, UUID.randomUUID(), 0)).hasStatus(HttpStatus.NOT_FOUND);
        var doc = indexed(a, "gone", "Old text.", a.all());
        documents.delete(new DocumentDeletion(a.id, null, "test", "gone", VERSIONS.incrementAndGet()));
        assertThat(getText(AdminTokens.worker(), a.id, doc.id(), doc.version())).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(report(AdminTokens.worker(), a.id, doc.id(), doc.version(), AWS_KEY_FINDING))
                .hasStatus(HttpStatus.NOT_FOUND);
        assertThat(scans(doc.id())).isZero();
    }

    // --- tenants ------------------------------------------------------------------------------

    @Test
    void anotherTenantsDocumentDoesNotExist() {
        var doc = indexed(a, "tenant-a", "A's plans.", a.all());
        // the worker names the tenant from the event; a wrong one finds nothing and writes nothing
        assertThat(getText(AdminTokens.worker(), b.id, doc.id(), doc.version())).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(report(AdminTokens.worker(), b.id, doc.id(), doc.version(), AWS_KEY_FINDING))
                .hasStatus(HttpStatus.NOT_FOUND);
        assertThat(scans(doc.id())).isZero();

        assertThat(report(AdminTokens.worker(), a.id, doc.id(), doc.version(), AWS_KEY_FINDING)).hasStatusOk();
        var bView = mvc.get().uri("/api/v1/workspace/sensitive-findings").with(workspaceAdmin(b, "bob")).exchange();
        assertThat(bView).hasStatusOk();
        assertThat(bView).bodyJson().extractingPath("$.documents").asArray().isEmpty();
        assertThat(bView).bodyJson().extractingPath("$.scannedDocuments").isEqualTo(0);
    }

    // --- reports ------------------------------------------------------------------------------

    @Test
    void reportsAreIdempotentAndNeverGoBackwards() {
        var v1 = indexed(a, "versions", "First draft.", a.all());
        var v2 = indexed(a, "versions", "Second draft with a card number.", a.all());

        assertThat(report(AdminTokens.worker(), a.id, v2.id(), v2.version(), CARD_FINDING)).bodyJson()
                .extractingPath("$.outcome").isEqualTo("stored");
        // redelivered: same result
        assertThat(report(AdminTokens.worker(), a.id, v2.id(), v2.version(), CARD_FINDING)).bodyJson()
                .extractingPath("$.outcome").isEqualTo("stored");
        assertThat(findings(v2.id())).singleElement().satisfies(f -> assertThat(f.get("finding_type")).isEqualTo("credit_card"));

        // a late report about the older version is acknowledged and ignored
        assertThat(report(AdminTokens.worker(), a.id, v1.id(), v1.version(), AWS_KEY_FINDING)).bodyJson()
                .extractingPath("$.outcome").isEqualTo("stale");
        assertThat(findings(v2.id())).singleElement().satisfies(f -> assertThat(f.get("finding_type")).isEqualTo("credit_card"));
        assertThat(jdbc.sql("SELECT source_version FROM sensitive_scan WHERE document_id = ?").param(v2.id())
                .query(Long.class).single()).isEqualTo(v2.version());

        // a version the document doesn't have yet is refused
        assertThat(report(AdminTokens.worker(), a.id, v2.id(), v2.version() + 1, CARD_FINDING))
                .hasStatus(HttpStatus.UNPROCESSABLE_CONTENT);

        // the same version again replaces: a clean re-scan clears the findings but keeps the scan
        assertThat(report(AdminTokens.worker(), a.id, v2.id(), v2.version(), "[]")).hasStatusOk();
        assertThat(findings(v2.id())).isEmpty();
        assertThat(scans(v2.id())).isOne();
    }

    @Test
    void reportsCarryTypesCountsAndPassagesOnly() {
        var doc = indexed(a, "shape", "Text.", a.all());
        assertThat(report(AdminTokens.worker(), a.id, doc.id(), doc.version(), AWS_KEY_FINDING)).hasStatusOk();
        assertThat(findings(doc.id())).singleElement().satisfies(f -> {
            assertThat(f.get("match_count")).isEqualTo(2);
            assertThat(f.get("severity")).isEqualTo("high");
            assertThat(f.get("category")).isEqualTo("secret");
        });
        // passages are de-duplicated and sorted
        assertThat(jdbc.sql("SELECT passages::text FROM sensitive_finding WHERE document_id = ?").param(doc.id())
                .query(String.class).single()).isEqualTo("{0,3}");

        // anything that isn't a well-formed finding is refused, and the stored ones stay
        for (String bad : List.of(
                "[{\"type\": \"AWS KEY\", \"category\": \"secret\", \"severity\": \"high\", \"count\": 1, \"passages\": []}]",
                "[{\"type\": \"x\", \"category\": \"password\", \"severity\": \"high\", \"count\": 1, \"passages\": []}]",
                "[{\"type\": \"x\", \"category\": \"pii\", \"severity\": \"critical\", \"count\": 1, \"passages\": []}]",
                "[{\"type\": \"x\", \"category\": \"pii\", \"severity\": \"low\", \"count\": 0, \"passages\": []}]",
                "[{\"type\": \"x\", \"category\": \"pii\", \"severity\": \"low\", \"count\": 1, \"passages\": [-1]}]",
                AWS_KEY_FINDING.substring(0, AWS_KEY_FINDING.length() - 1) + "," + AWS_KEY_FINDING.substring(1))) {
            assertThat(report(AdminTokens.worker(), a.id, doc.id(), doc.version(), bad)).as(bad)
                    .hasStatus(HttpStatus.BAD_REQUEST);
        }
        assertThat(findings(doc.id())).hasSize(1);
    }

    // --- deletion -----------------------------------------------------------------------------

    @Test
    void findingsLeaveWithTheirDocument() {
        var doc = indexed(a, "leaving", "Text.", a.all());
        assertThat(report(AdminTokens.worker(), a.id, doc.id(), doc.version(), AWS_KEY_FINDING)).hasStatusOk();
        documents.delete(new DocumentDeletion(a.id, null, "test", "leaving", VERSIONS.incrementAndGet()));
        // the document row stays as a tombstone; its findings are removed after the deletion commits
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> scans(doc.id()) == 0);
        assertThat(findings(doc.id())).isEmpty();
    }

    @Test
    void removingTheDocumentRowCascades() {
        var doc = indexed(a, "purged", "Text.", a.all());
        assertThat(report(AdminTokens.worker(), a.id, doc.id(), doc.version(), AWS_KEY_FINDING)).hasStatusOk();
        jdbc.sql("DELETE FROM document WHERE id = ?").param(doc.id()).update();
        assertThat(scans(doc.id())).isZero();
        assertThat(findings(doc.id())).isEmpty();
    }

    // --- the workspace admin's view -----------------------------------------------------------

    @Test
    void workspaceAdminsSeeFindingsWithTitlesOnlyForDocumentsTheyCanRead() {
        var open = indexed(a, "open", "Shared text.", a.u("olga"), a.u("emil"));
        var hidden = indexed(a, "hidden", "Emil's text.", a.u("emil"));
        var clean = indexed(a, "clean", "Nothing to see.", a.all());
        assertThat(report(AdminTokens.worker(), a.id, open.id(), open.version(), CARD_FINDING)).hasStatusOk();
        assertThat(report(AdminTokens.worker(), a.id, hidden.id(), hidden.version(), AWS_KEY_FINDING)).hasStatusOk();
        assertThat(report(AdminTokens.worker(), a.id, clean.id(), clean.version(), "[]")).hasStatusOk();

        var view = mvc.get().uri("/api/v1/workspace/sensitive-findings").with(workspaceAdmin(a, "olga")).exchange();
        assertThat(view).hasStatusOk();
        assertThat(view).bodyJson().extractingPath("$.scannedDocuments").isEqualTo(3);
        assertThat(view).bodyJson().extractingPath("$.documentsWithFindings").isEqualTo(2);
        // high severity first; the clean document isn't listed
        assertThat(view).bodyJson().extractingPath("$.documents[*].documentId").asArray()
                .containsExactly(hidden.id().toString(), open.id().toString());
        assertThat(view).bodyJson().extractingPath("$.documents[0].readable").isEqualTo(false);
        assertThat(view).bodyJson().extractingPath("$.documents[0].title").isNull();
        assertThat(view).bodyJson().extractingPath("$.documents[0].url").isNull();
        assertThat(view).bodyJson().extractingPath("$.documents[0].severity").isEqualTo("high");
        assertThat(view).bodyJson().extractingPath("$.documents[0].findings[0].type").isEqualTo("aws_access_key_id");
        assertThat(view).bodyJson().extractingPath("$.documents[1].readable").isEqualTo(true);
        assertThat(view).bodyJson().extractingPath("$.documents[1].title").isEqualTo("Doc open");
        assertThat(view).bodyJson().extractingPath("$.documents[1].url").isEqualTo("https://x.test/open");
        assertThat(view).bodyJson().extractingPath("$.documents[1].source").isEqualTo("test");
        assertThat(view).bodyJson().extractingPath("$.documents[1].findings[0].inTitle").isEqualTo(true);

        // employees don't get the view at all
        assertThat(mvc.get().uri("/api/v1/workspace/sensitive-findings")
                .with(AdminTokens.employee(a.slug, a.ref("emil").userId().toString())).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
    }
}
