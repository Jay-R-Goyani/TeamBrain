package com.teambrain.search;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.agents.AgentService;
import com.teambrain.answers.AnswerService;
import com.teambrain.documents.DocumentWrite;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.Users;
import com.teambrain.permissions.Acl;
import com.teambrain.permissions.CurrentUsers.CurrentUser;
import com.teambrain.permissions.PermissionFixtures;
import com.teambrain.permissions.PermissionFixtures.TestTenant;
import com.teambrain.search.SearchService.CountFilter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Counting questions: exact numbers over what the asker can read, never more. Ana (eng) and Hal (hr)
 * see different tickets; another company's tickets never count; quarantined, deleted and stale
 * unverifiable documents don't count.
 */
@IntegrationTest
class CountTests {

    static final AtomicLong VERSION = new AtomicLong(5_000_000);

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
    SearchService search;
    @Autowired
    AgentService agents;
    @Autowired
    com.teambrain.indexing.IndexingService indexing;

    TestTenant a;
    TestTenant b;

    @BeforeEach
    void setUp() {
        var fixtures = new PermissionFixtures(jdbc, identityImport, sourceIdentities, users, documents);
        a = fixtures.tenant("cnt");
        a.group("eng").group("hr").member("eng", "ana").member("hr", "hal").sync();
        b = fixtures.tenant("cnb");
        b.user("bea");
        b.sync();
        ticket(a, "T1", "Checkout timeout on payment", "open", "high", "payments", "2026-11-20T10:00:00Z", a.all());
        ticket(a, "T2", "Checkout button misaligned", "open", "high", "web", "2026-11-25T10:00:00Z", a.all());
        ticket(a, "T3", "Login is slow", "open", "low", "platform", "2026-10-02T10:00:00Z", a.all());
        ticket(a, "T4", "Old checkout bug", "resolved", "medium", "payments", "2025-03-02T10:00:00Z", a.all());
        ticket(a, "T5", "Search crash", "In Progress", "Highest", "web", "2026-11-28T10:00:00Z", a.g("eng"));
        ticket(a, "H1", "Salary correction for checkout team", "open", "high", "hr", "2026-11-21T10:00:00Z", a.g("hr"));
        ticket(a, "H2", "Offer letter delay", "open", "high", "hr", "2026-11-22T10:00:00Z", a.g("hr"));
        ticket(b, "B1", "Checkout outage at other company", "open", "high", "payments", "2026-11-20T10:00:00Z", b.all());
        // a page isn't a ticket
        write(a, "P1", "Checkout runbook", "page", Map.of("author", "ana"), a.all());
        // quarantined: nobody may count it
        documents.upsert(new DocumentWrite(a.id, a.slug, null, "kayzen", "Q1", VERSION.incrementAndGet(), "Quarantined ticket",
                null, "ticket", Instant.now(), Map.of("status", "open", "priority", "high"), Acl.nobody(), bytes("q"),
                "text/plain", false, "unreadable", Instant.now()));
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> jdbc.sql("""
                SELECT count(*) FROM document d WHERE d.tenant_id IN (?, ?) AND d.deleted_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM document_index i WHERE i.document_id = d.id)""")
                .params(a.id, b.id).query(Long.class).single() == 0);
        indexing.drain();
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    void ticket(TestTenant t, String id, String title, String status, String priority, String team, String created,
            String... acl) {
        write(t, id, title, "ticket", Map.of("status", status, "priority", priority, "team", team, "created_at", created,
                "author", "ana@x.test"), acl);
    }

    void write(TestTenant t, String id, String title, String type, Map<String, Object> metadata, String... acl) {
        documents.upsert(new DocumentWrite(t.id, t.slug, null, "kayzen", id, VERSION.incrementAndGet(), title,
                "https://src.test/" + id, type, Instant.parse("2026-11-01T10:00:00Z"), metadata, new Acl(List.of(acl)),
                bytes(title), "text/plain"));
    }

    CountFilter tickets(Map<String, List<String>> where, String groupBy) {
        return new CountFilter(List.of("ticket", "issue"), where, null, null, null, groupBy);
    }

    @Test
    void countsOnlyWhatEachPersonCanRead() {
        var open = Map.of("status", List.of("open", "in progress"));
        assertThat(search.count(a.ref("ana"), tickets(open, null), 0).total()).isEqualTo(4);  // T1 T2 T3 T5
        assertThat(search.count(a.ref("hal"), tickets(open, null), 0).total()).isEqualTo(5);  // T1 T2 T3 H1 H2
        assertThat(search.count(b.ref("bea"), tickets(open, null), 0).total()).isEqualTo(1);
        // every readable ticket, of any status
        assertThat(search.count(a.ref("ana"), tickets(Map.of(), null), 0).total()).isEqualTo(5);
    }

    @Test
    void groupsFiltersDatesAndWords() {
        var byPriority = search.count(a.ref("ana"), tickets(Map.of(), "priority"), 0);
        assertThat(byPriority.groups()).containsExactly(Map.entry("high", 2L), Map.entry("highest", 1L),
                Map.entry("low", 1L), Map.entry("medium", 1L));

        var high = Map.of("priority", List.of("high", "highest"));
        assertThat(search.count(a.ref("ana"), tickets(high, "team"), 0).groups())
                .containsExactly(Map.entry("web", 2L), Map.entry("payments", 1L));

        var november = new CountFilter(List.of("ticket"), Map.of(), Instant.parse("2026-11-01T00:00:00Z"),
                Instant.parse("2026-12-01T00:00:00Z"), null, null);
        assertThat(search.count(a.ref("ana"), november, 0).total()).isEqualTo(3);  // T1 T2 T5

        var checkout = new CountFilter(List.of("ticket"), Map.of(), null, null, "checkout", null);
        assertThat(search.count(a.ref("ana"), checkout, 0).total()).isEqualTo(3);  // T1 T2 T4, not H1 or the page
        assertThat(search.count(a.ref("hal"), checkout, 0).total()).isEqualTo(4);  // + H1
    }

    @Test
    void examplesAreReadableDocumentsOnly() {
        var tally = search.count(a.ref("ana"), tickets(Map.of("priority", List.of("high")), null), 3);
        var titles = jdbc.sql("SELECT title FROM document WHERE id = ANY(?)")
                .param(tally.examples().toArray(UUID[]::new)).query(String.class).list();
        assertThat(titles).isNotEmpty().allSatisfy(t -> assertThat(t).startsWith("Checkout"));
    }

    @Test
    void staleDocumentsCountOnlyOnceConfirmed() {
        // these sample documents have no connector to ask, so stale ones can't be confirmed: they don't count
        jdbc.sql("UPDATE document SET acl_observed_at = now() - interval '1 hour' WHERE tenant_id = ? AND external_id = 'T1'")
                .param(a.id).update();
        assertThat(search.count(a.ref("ana"), tickets(Map.of("status", List.of("open")), null), 0).total()).isEqualTo(2);
    }

    @Test
    void theAgentAnswersACountQuestionWithTheNumberAndNoModel() {
        var ana = new CurrentUser(a.ref("ana"), a.slug, a.email("ana"), "ana");
        var result = agents.run(ana, "How many open high-priority tickets do we have, by team?", null,
                AgentService.Listener.NONE);

        assertThat(result.model()).isEqualTo(AnswerService.COMPUTED_MODEL);
        assertThat(result.status()).isEqualTo(AnswerService.Status.ANSWERED);
        assertThat(result.text()).contains("**2**", "open, high-priority tickets", "| web | 1 |", "| payments | 1 |")
                .doesNotContain("hr");
        assertThat(result.citations()).isNotEmpty().allSatisfy(c -> assertThat(c.title()).startsWith("Checkout"));

        var hal = new CurrentUser(a.ref("hal"), a.slug, a.email("hal"), "hal");
        assertThat(agents.run(hal, "How many open high-priority tickets do we have?", null, AgentService.Listener.NONE).text())
                .contains("**4**");
    }

    @Test
    void nothingMatchingSaysSoHonestly() {
        var ana = new CurrentUser(a.ref("ana"), a.slug, a.email("ana"), "ana");
        var result = agents.run(ana, "How many critical tickets were created in 2024?", null, AgentService.Listener.NONE);
        assertThat(result.text()).startsWith("I couldn't find any critical-priority tickets created in 2024");
        assertThat(Duration.ofMillis(result.latencyMs())).isLessThan(Duration.ofSeconds(10));
    }
}
