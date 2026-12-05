package com.teambrain.answers;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.answers.AnswerService.Status;
import com.teambrain.answers.ChatProvider.Grounding;
import com.teambrain.answers.internal.ConversationRepository;
import com.teambrain.documents.DocumentWrite;
import com.teambrain.documents.Documents;
import com.teambrain.graph.ExpertFinder;
import com.teambrain.graph.KnowledgeGraph;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.Users;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.Acl;
import com.teambrain.permissions.CurrentUsers.CurrentUser;
import com.teambrain.permissions.PermissionFixtures;
import com.teambrain.permissions.PermissionFixtures.TestTenant;
import com.teambrain.search.SearchService;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Summaries read far more than one answer's eight passages, in batches that each fit the model's window,
 * and keep every guarantee of an answer: only readable sources, citations checked against them.
 */
@IntegrationTest
class SummaryTests {

    static final AtomicLong VERSION = new AtomicLong(7_000_000);

    @Autowired
    SearchService search;
    @Autowired
    ExpertFinder experts;
    @Autowired
    KnowledgeGraph knowledgeGraph;
    @Autowired
    ConversationRepository conversations;
    @Autowired
    AnswerProperties props;
    @Autowired
    MeterRegistry meters;
    @Autowired
    Documents documents;
    @Autowired
    IndexingService indexing;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    IdentityImport identityImport;
    @Autowired
    SourceIdentities sourceIdentities;
    @Autowired
    Users users;

    /** Writes one cited sentence per source; when combining notes (N1..), passes their text through. */
    static final class Notes implements ChatProvider {
        final List<Grounding> prompts = new ArrayList<>();

        @Override
        public String model() {
            return "notes";
        }

        @Override
        public String generate(Grounding g) {
            prompts.add(g);
            if (g.sources().stream().allMatch(s -> s.id().startsWith("N"))) {
                return g.sources().stream().map(Source::text).collect(Collectors.joining("\n"));
            }
            return g.sources().stream().map(s -> {
                String first = s.text().split("(?<=\\.)\\s")[0];
                return first + " [" + s.id() + "]";
            }).collect(Collectors.joining("\n"));
        }
    }

    TestTenant t;
    final Notes model = new Notes();
    AnswerService answers;

    @BeforeEach
    void setUp() {
        t = new PermissionFixtures(jdbc, identityImport, sourceIdentities, users, documents).tenant("sum");
        t.group("eng").group("hr").member("eng", "ana").member("hr", "hal").sync();
        for (int i = 1; i <= 14; i++) {
            var text = new StringBuilder("# Project Orion update " + i + "\n\n");
            text.append("Project Orion milestone ").append(i).append(" covers the checkout redesign workstream number ")
                    .append(i).append(". ");
            for (int k = 0; k < 18; k++) {
                text.append("Project Orion engineers reviewed the rollout plan for region ").append(i).append(" step ")
                        .append(k).append(" and recorded the outcome in the tracker. ");
            }
            write("orion-" + i, "Project Orion update " + i, text.toString(), t.all());
        }
        write("orion-hr", "Project Orion compensation", "Project Orion bonuses are ORION-SECRET for the core team.",
                t.g("hr"));
        Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> jdbc.sql("""
                SELECT count(*) FROM document d WHERE d.tenant_id = ? AND d.deleted_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM document_index i WHERE i.document_id = d.id)""")
                .param(t.id).query(Long.class).single() == 0);
        indexing.drain();
        answers = new AnswerService(search, experts, knowledgeGraph, model, conversations, props, meters, Clock.systemUTC());
    }

    void write(String id, String title, String text, String... acl) {
        documents.upsert(new DocumentWrite(t.id, t.slug, null, "kayzen", id, VERSION.incrementAndGet(), title,
                "https://src.test/" + id, "project_note", Instant.parse("2026-11-01T10:00:00Z"), Map.of(),
                new Acl(List.of(acl)), text.getBytes(StandardCharsets.UTF_8), "text/markdown"));
    }

    CurrentUser user(String name) {
        return new CurrentUser(t.ref(name), t.slug, t.email(name), name);
    }

    @Test
    void readsMuchMoreThanOneAnswerInBatchesThenCombines() {
        var summary = answers.summarize(user("ana"), "Summarize everything about Project Orion", "Project Orion", null,
                AnswerService.Listener.NONE);

        assertThat(summary.status()).isEqualTo(Status.ANSWERED);
        // a normal answer cites at most 8 passages; the summary covers far more documents
        assertThat(summary.citations().stream().map(Citation::documentId).distinct().count()).isGreaterThan(8);
        // at least two batches plus the combining call, each within the prompt budget
        assertThat(model.prompts.size()).isGreaterThanOrEqualTo(3);
        assertThat(model.prompts).allSatisfy(g -> assertThat(g.systemPrompt().length() + g.userPrompt().length())
                .isLessThanOrEqualTo(props.maxPromptChars() + 2_000));
        assertThat(model.prompts.getFirst().systemPrompt()).contains("thorough summary");
    }

    @Test
    void neverReadsOrCitesWhatTheAskerCantSee() {
        var summary = answers.summarize(user("ana"), "Summarize Project Orion", "Project Orion bonuses", null,
                AnswerService.Listener.NONE);
        assertThat(String.join("\n", model.prompts.stream().map(Grounding::userPrompt).toList()))
                .doesNotContain("ORION-SECRET");
        assertThat(summary.text()).doesNotContain("ORION-SECRET");
        assertThat(summary.citations()).noneSatisfy(c -> assertThat(c.title()).isEqualTo("Project Orion compensation"));
    }

    @Test
    void nothingReadableMeansNotEnoughInformationWithoutAModelCall() {
        var summary = answers.summarize(user("ana"), "Summarize the zephyr kiwi", "zephyr kiwi", null,
                AnswerService.Listener.NONE);
        assertThat(summary.status()).isEqualTo(Status.INSUFFICIENT_EVIDENCE);
        assertThat(model.prompts).isEmpty();
    }
}
