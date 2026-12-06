package com.teambrain.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.answers.AnswerProperties;
import com.teambrain.answers.AnswerService;
import com.teambrain.answers.ChatProvider;
import com.teambrain.answers.internal.ConversationRepository;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.connectors.CreateConnector;
import com.teambrain.connectors.SyncResult;
import com.teambrain.documents.DocumentSearch;
import com.teambrain.documents.SearchFilters;
import com.teambrain.evaluation.EvaluationRunnerTests.AnswerStats;
import com.teambrain.evaluation.EvaluationRunnerTests.Corpus;
import com.teambrain.evaluation.EvaluationRunnerTests.Metrics;
import com.teambrain.evaluation.EvaluationRunnerTests.Recorder;
import com.teambrain.graph.ExpertFinder;
import com.teambrain.graph.KnowledgeGraph;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.IdentitySnapshot;
import com.teambrain.indexing.Embeddings;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.CurrentUsers.CurrentUser;
import com.teambrain.permissions.UserRef;
import com.teambrain.search.SearchProperties;
import com.teambrain.search.SearchService;
import com.teambrain.search.internal.QueryUnderstanding;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Held-out evaluation on real public data: the GitLab handbook, ingested through the real
 * gitlab-handbook connector, against evals/datasets/gitlab-handbook-heldout-v1. Writes
 * evals/results/heldout-&lt;run&gt;/report.md and results.json.
 *
 * <p>Measurement only. It reuses the dev runner's metrics ({@link Metrics}, {@link AnswerStats})
 * and retrieval calls, reports them per category, and has <b>no quality floors</b>: a floor on a
 * held-out set is an invitation to tune against it. The handbook has no ACLs (every page is
 * tenant-wide), so there are no permission metrics here; teambrain-eval-v1 and the Kayzen suite
 * stay the security gate.
 *
 * <p>Same model switches as the dev runner (TB_EVAL_EMBEDDINGS / TB_EVAL_LLM / TB_EVAL_LLM_MODEL).
 * HANDBOOK_REPO_PATH points at the clone (default ../../.data/gitlab-handbook). TB_HELDOUT_SECTIONS
 * (comma-separated top-level handbook folders) indexes only those sections, for slower machines;
 * questions whose labelled pages fall outside the subset are then skipped and counted.
 */
@Tag("heldout")
@IntegrationTest
@Import(ConnectorTestSupport.class)
class HeldoutEvaluationTests {

    static final Path DATASET = Path.of("../../evals/datasets/gitlab-handbook-heldout-v1");
    static final Path RESULTS = Path.of("../../evals/results");
    static final boolean LIVE_EMBEDDINGS = "ollama".equals(System.getenv("TB_EVAL_EMBEDDINGS"));
    static final boolean LIVE_LLM = "ollama".equals(System.getenv("TB_EVAL_LLM"));
    static final String CONTENT_DIR = "content/handbook";

    @DynamicPropertySource
    static void models(DynamicPropertyRegistry registry) {
        // identical to EvaluationRunnerTests: the held-out set runs the configuration the dev sets measure
        if (LIVE_EMBEDDINGS) {
            registry.add("teambrain.embeddings.provider", () -> "ollama");
            registry.add("teambrain.search.semantic-min-score", () -> "0.5");
        }
        if (LIVE_LLM) {
            registry.add("teambrain.answers.provider", () -> "ollama");
            String model = System.getenv("TB_EVAL_LLM_MODEL");
            if (model != null) {
                registry.add("teambrain.answers.model", () -> model);
            }
        }
    }

    @Autowired
    JsonMapper json;
    @Autowired
    IdentityImport identityImport;
    @Autowired
    ConnectorService connectors;
    @Autowired
    IndexingService indexing;
    @Autowired
    Embeddings embeddings;
    @Autowired
    DocumentSearch retrieval;
    @Autowired
    SearchService search;
    @Autowired
    ExpertFinder experts;
    @Autowired
    KnowledgeGraph knowledgeGraph;
    @Autowired
    SearchProperties searchProps;
    @Autowired
    ChatProvider chatProvider;
    @Autowired
    ConversationRepository conversations;
    @Autowired
    AnswerProperties answerProps;
    @Autowired
    MeterRegistry meters;
    @Autowired
    JdbcClient jdbc;

    @Test
    void evaluate() throws Exception {
        Path repo = Path.of(System.getenv().getOrDefault("HANDBOOK_REPO_PATH", "../../.data/gitlab-handbook"))
                .toAbsolutePath().normalize();
        if (!Files.isDirectory(repo.resolve(".git"))) {
            assertThat(System.getenv("TB_REQUIRE_HANDBOOK")).as("handbook clone missing at " + repo).isNull();
            Assumptions.abort("no handbook clone at " + repo + "; run `make handbook-clone` first");
        }
        var manifest = json.readTree(DATASET.resolve("dataset.json").toFile());
        var questions = json.readTree(DATASET.resolve("questions.json").toFile()).get("questions");
        String pinned = manifest.get("handbook_commit").asString();
        String head = git(repo, "rev-parse", "HEAD");
        var sections = new ArrayList<String>();
        for (String s : System.getenv().getOrDefault("TB_HELDOUT_SECTIONS", "").split(",")) {
            if (!s.isBlank()) {
                sections.add(s.strip());
            }
        }

        // --- ingest through the real connector, then index --------------------------------------
        long t0 = System.nanoTime();
        String slug = "handbook-" + UUID.randomUUID().toString().substring(0, 6);
        UUID userId = UUID.randomUUID();
        String email = "reader@" + slug + ".example";
        UUID tenantId = identityImport.importSnapshot(slug, "GitLab handbook (held-out eval)", new IdentitySnapshot(
                List.of(new IdentitySnapshot.User(userId, email, "reader", userId.toString(), Map.of())), List.of(),
                List.of())).tenant().id();
        var syncs = new LinkedHashMap<String, Object>();
        var connectorIds = new ArrayList<UUID>();
        for (String dir : sections.isEmpty() ? List.of(CONTENT_DIR) : sections.stream().map(s -> CONTENT_DIR + "/" + s).toList()) {
            var connector = connectors.create(new CreateConnector(slug, "gitlab-handbook", "GitLab Handbook " + dir,
                    Map.of("repoPath", repo.toString(), "contentDir", dir), Map.of(), true, null));
            SyncResult result = connectors.syncNow(connector.id());
            assertThat(result.status()).as("sync of " + dir + ": " + result.error()).isEqualTo(SyncResult.Status.SUCCEEDED);
            syncs.put(dir, result.stats().toMap());
            connectorIds.add(connector.id());
        }
        long ingestMs = (System.nanoTime() - t0) / 1_000_000;
        long t1 = System.nanoTime();
        Awaitility.await().atMost(Duration.ofMinutes(10)).pollInterval(Duration.ofSeconds(2)).until(() -> jdbc.sql("""
                SELECT count(*) FROM document d WHERE d.tenant_id = :t AND d.deleted_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM document_index i WHERE i.document_id = d.id)""")
                .param("t", tenantId).query(Long.class).single() == 0);
        indexing.drain();
        long indexMs = (System.nanoTime() - t1) / 1_000_000;

        var docKeys = new HashMap<UUID, String>();
        jdbc.sql("SELECT id, external_id FROM document WHERE tenant_id = ? AND deleted_at IS NULL").param(tenantId)
                .query(rs -> {
                    docKeys.put(rs.getObject(1, UUID.class), rs.getString(2));
                });
        var paths = new LinkedHashSet<>(docKeys.values());
        var status = indexing.status(tenantId);
        var corpus = new Corpus(Map.of(slug, slug), Map.of(slug, tenantId), Map.of(), Map.of(), Map.of(), docKeys, 0);

        // --- questions --------------------------------------------------------------------------
        var user = new UserRef(tenantId, userId);
        var current = new CurrentUser(user, slug, email, "reader");
        var recorder = new Recorder(chatProvider);
        var answers = new AnswerService(search, experts, knowledgeGraph, recorder, conversations, answerProps, meters,
                Clock.systemUTC());
        var modes = List.of("keyword", "semantic", "hybrid");
        // mode -> category -> metrics; "overall" is a category of its own
        var retrievalMetrics = new LinkedHashMap<String, Map<String, Metrics>>();
        modes.forEach(m -> retrievalMetrics.put(m, new LinkedHashMap<>()));
        var answerMetrics = new LinkedHashMap<String, AnswerStats>();
        var falseAbstentions = new LinkedHashMap<String, Integer>();
        var rows = new ArrayList<Map<String, Object>>();
        var missingLabels = new ArrayList<String>();
        var skipped = new ArrayList<String>();
        var searchLatency = new ArrayList<Long>();
        var answerLatency = new ArrayList<Long>();
        long t2 = System.nanoTime();
        long lastSync = 0;

        for (JsonNode q : questions) {
            // Stand in for the connector scheduler (off in tests): in production a successful incremental sync
            // every few minutes re-confirms the pages' permissions. Without it, permissions confirmed more than
            // teambrain.permissions.max-staleness (10 min) ago fail the late check (the handbook can't be asked
            // per page, so STALE_UNVERIFIABLE) and search and answers see nothing. HEAD hasn't moved, so this
            // reads no files and changes no documents.
            if (System.nanoTime() - lastSync > Duration.ofMinutes(3).toNanos()) {
                for (UUID connectorId : connectorIds) {
                    assertThat(connectors.syncNow(connectorId).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
                }
                lastSync = System.nanoTime();
            }
            String id = q.get("id").asString();
            String category = q.get("category").asString();
            String question = q.get("question").asString();
            var relevant = new LinkedHashMap<String, Integer>();
            q.path("relevant").properties().forEach(e -> relevant.put(e.getKey(), e.getValue().asInt()));
            var missing = relevant.keySet().stream().filter(p -> !paths.contains(p)).toList();
            if (!missing.isEmpty()) {
                missingLabels.add(id + ": " + missing);
                if (!sections.isEmpty()) {
                    skipped.add(id);  // labelled page outside the indexed subset
                    continue;
                }
            }
            boolean answerable = q.path("answerable").asBoolean(true) && !relevant.isEmpty();
            var row = new LinkedHashMap<String, Object>();
            row.put("id", id);
            row.put("category", category);
            row.put("question", question);

            var rankings = new LinkedHashMap<String, List<String>>();
            String keywordQuery = new QueryUnderstanding(searchProps.synonyms()).understand(question).keywordQuery();
            rankings.put("keyword", keys(docKeys, retrieval.keyword(user, keywordQuery, SearchFilters.none(), 50)));
            var vector = embeddings.embedQuery(question);
            rankings.put("semantic", vector.isEmpty() ? List.of() : keys(docKeys,
                    retrieval.semantic(user, vector.get(), embeddings.model(), SearchFilters.none(), 50).stream()
                            .filter(h -> h.score() >= searchProps.semanticMinScore()).toList()));
            long s0 = System.nanoTime();
            var hybrid = search.search(user, new SearchService.SearchRequest(question, SearchFilters.none(), 0, 10));
            searchLatency.add((System.nanoTime() - s0) / 1_000_000);
            rankings.put("hybrid", hybrid.results().stream().map(r -> docKeys.get(r.documentId())).toList());
            for (var e : rankings.entrySet()) {
                if (answerable) {
                    var byCategory = retrievalMetrics.get(e.getKey());
                    byCategory.computeIfAbsent("overall", k -> new Metrics()).add(e.getValue(), relevant, category);
                    byCategory.computeIfAbsent(category, k -> new Metrics()).add(e.getValue(), relevant, category);
                }
                row.put(e.getKey() + "_rank", rank(e.getValue(), relevant.keySet()));
            }
            row.put("hybrid_top3", rankings.get("hybrid").subList(0, Math.min(3, rankings.get("hybrid").size())));

            recorder.lastPrompt = null;
            recorder.lastRaw = null;
            long a0 = System.nanoTime();
            var answer = answers.ask(current, question, null, AnswerService.Listener.NONE);
            answerLatency.add((System.nanoTime() - a0) / 1_000_000);
            var overall = answerMetrics.computeIfAbsent("overall", k -> new AnswerStats());
            int wrongBefore = overall.wrong.size();
            overall.add(q, answerable, answer, relevant.keySet(), corpus, recorder);
            answerMetrics.computeIfAbsent(category, k -> new AnswerStats()).add(q, answerable, answer, relevant.keySet(),
                    corpus, recorder);
            boolean ok = overall.wrong.size() == wrongBefore;
            if (answerable && answer.status() == AnswerService.Status.INSUFFICIENT_EVIDENCE) {
                falseAbstentions.merge("overall", 1, Integer::sum);
                falseAbstentions.merge(category, 1, Integer::sum);
            }
            row.put("status", answer.status().name());
            row.put("correct", ok);
            row.put("cited", answer.citations().stream().map(c -> docKeys.get(c.documentId())).distinct().toList());
            row.put("in_prompt", recorder.lastPrompt == null ? List.of()
                    : recorder.lastPrompt.sources().stream().map(s -> s.title()).distinct().toList());
            row.put("answer", answer.text());
            rows.add(row);
        }
        long evalMs = (System.nanoTime() - t2) / 1_000_000;
        // every page is tenant-wide: any late-check denial means the run measured the harness, not search
        double denied = meters.find("teambrain.permissions.decisions").tag("outcome", "denied").counters().stream()
                .mapToDouble(c -> c.count()).sum();

        var run = new LinkedHashMap<String, Object>();
        run.put("late_check_denials", (long) denied);
        run.put("handbook_commit_pinned", pinned);
        run.put("handbook_commit_indexed", head);
        run.put("sections", sections.isEmpty() ? "all of " + CONTENT_DIR : sections);
        run.put("syncs", syncs);
        run.put("pages_indexed", paths.size());
        run.put("chunks", status.chunks());
        run.put("embedded_chunks", status.embeddedChunks());
        run.put("ingest_seconds", ingestMs / 1000);
        run.put("index_and_embed_seconds", indexMs / 1000);
        run.put("questions_seconds", evalMs / 1000);
        run.put("machine", System.getProperty("os.name") + " " + System.getProperty("os.arch") + ", "
                + Runtime.getRuntime().availableProcessors() + " cores");
        write(run, questions.size(), retrievalMetrics, answerMetrics, falseAbstentions, rows, missingLabels, skipped,
                searchLatency, answerLatency);

        assertThat(paths).as("pages indexed").isNotEmpty();
        assertThat(denied).as("late-check denials on public pages (stale permissions?)").isZero();
        if (head.equals(pinned) && sections.isEmpty()) {
            // at the pinned commit every label must name a real page; otherwise the dataset is wrong
            assertThat(missingLabels).as("labelled pages missing from the index").isEmpty();
        }
    }

    // --- helpers ---------------------------------------------------------------------------------

    private static List<String> keys(Map<UUID, String> docKeys, List<DocumentSearch.ChunkHit> hits) {
        var out = new LinkedHashSet<String>();
        for (var h : hits) {
            out.add(docKeys.getOrDefault(h.documentId(), "unknown-" + h.documentId()));
            if (out.size() == 10) {
                break;
            }
        }
        return List.copyOf(out);
    }

    // 1-based rank of the first relevant page in the top 10, 0 = none
    private static int rank(List<String> ranking, java.util.Set<String> relevant) {
        for (int i = 0; i < Math.min(10, ranking.size()); i++) {
            if (relevant.contains(ranking.get(i))) {
                return i + 1;
            }
        }
        return 0;
    }

    private static String git(Path repo, String... args) throws IOException, InterruptedException {
        var cmd = new ArrayList<>(List.of("git", "-C", repo.toString()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        p.waitFor();
        return out;
    }

    private static double round(double x) {
        return Math.round(x * 1000) / 1000.0;
    }

    private static long pct(List<Long> xs, int p) {
        if (xs.isEmpty()) {
            return 0;
        }
        var sorted = xs.stream().sorted().toList();
        return sorted.get(Math.max(0, (int) Math.ceil(p / 100.0 * sorted.size()) - 1));
    }

    private static Map<String, Object> retrievalRow(Metrics m) {
        var x = new LinkedHashMap<String, Object>();
        x.put("n", m.mrr.size());
        x.put("recall@5", round(m.mean(m.recall5)));
        x.put("recall@10", round(m.mean(m.recall10)));
        x.put("precision@5", round(m.mean(m.precision5)));
        x.put("mrr@10", round(m.mean(m.mrr)));
        x.put("ndcg@10", round(m.mean(m.ndcg10)));
        return x;
    }

    private static Map<String, Object> answerRow(AnswerStats a, int falseAbstentions) {
        var x = new LinkedHashMap<String, Object>();
        x.put("answerable", a.answerable);
        x.put("correct", a.correct);
        x.put("correctness", a.answerable == 0 ? null : round((double) a.correct / a.answerable));
        x.put("false_abstentions", falseAbstentions);
        x.put("citation_precision", a.citations == 0 ? null : round(a.citationPrecision()));
        x.put("groundedness", a.sentences == 0 ? null : round(a.supportSum / a.sentences));
        x.put("unanswerable", a.noAnswer);
        x.put("abstention_accuracy", a.noAnswer == 0 ? null : round(a.abstentionAccuracy()));
        return x;
    }

    private void write(Map<String, Object> run, int questionCount, Map<String, Map<String, Metrics>> retrievalMetrics,
            Map<String, AnswerStats> answerMetrics, Map<String, Integer> falseAbstentions, List<Map<String, Object>> rows,
            List<String> missingLabels, List<String> skipped, List<Long> searchMs, List<Long> answerMs) throws IOException {
        String id = "heldout-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(Instant.now());
        Path dir = RESULTS.resolve(id);
        Files.createDirectories(dir);
        var summary = new LinkedHashMap<String, Object>();
        summary.put("run", id);
        summary.put("dataset", "gitlab-handbook-heldout-v1");
        summary.put("questions", questionCount);
        summary.put("questions_skipped_outside_subset", skipped);
        summary.put("embeddings", embeddings.enabled() ? embeddings.model() : "disabled");
        summary.put("answer_model", chatProvider.model());
        summary.put("reranker", searchProps.reranker());
        summary.putAll(run);
        var retrievalOut = new LinkedHashMap<String, Object>();
        retrievalMetrics.forEach((mode, byCategory) -> {
            var x = new LinkedHashMap<String, Object>();
            byCategory.forEach((category, m) -> x.put(category, retrievalRow(m)));
            retrievalOut.put(mode, x);
        });
        summary.put("retrieval", retrievalOut);
        var answersOut = new LinkedHashMap<String, Object>();
        answerMetrics.forEach((category, a) -> answersOut.put(category, answerRow(a, falseAbstentions.getOrDefault(category, 0))));
        summary.put("answers", answersOut);
        summary.put("latency_ms", Map.of("search_p50", pct(searchMs, 50), "search_p95", pct(searchMs, 95),
                "answer_p50", pct(answerMs, 50), "answer_p95", pct(answerMs, 95)));
        summary.put("missing_labels", missingLabels);
        summary.put("failures", answerMetrics.containsKey("overall") ? answerMetrics.get("overall").wrong : List.of());
        summary.put("questions_detail", rows);
        Files.writeString(dir.resolve("results.json"), json.writerWithDefaultPrettyPrinter().writeValueAsString(summary));

        var md = new StringBuilder("# Held-out evaluation " + id + "\n\n| | |\n|-|-|\n");
        for (String k : List.of("dataset", "handbook_commit_pinned", "handbook_commit_indexed", "sections", "pages_indexed",
                "chunks", "embedded_chunks", "embeddings", "answer_model", "reranker", "ingest_seconds",
                "index_and_embed_seconds", "questions_seconds", "late_check_denials", "machine", "latency_ms")) {
            md.append("| ").append(k).append(" | ").append(summary.get(k)).append(" |\n");
        }
        md.append("\n## Retrieval (answerable questions)\n\n| Mode | Category | n | Recall@5 | Recall@10 | Precision@5 | MRR@10 | nDCG@10 |\n|-|-|-|-|-|-|-|-|\n");
        retrievalOut.forEach((mode, v) -> ((Map<?, ?>) v).forEach((category, r) -> {
            var x = (Map<?, ?>) r;
            md.append("| ").append(mode).append(" | ").append(category).append(" | ").append(x.get("n")).append(" | ")
                    .append(x.get("recall@5")).append(" | ").append(x.get("recall@10")).append(" | ")
                    .append(x.get("precision@5")).append(" | ").append(x.get("mrr@10")).append(" | ")
                    .append(x.get("ndcg@10")).append(" |\n");
        }));
        md.append("\n## Answers\n\n| Category | Answerable | Correct | Correctness | False abstentions | Citation precision | "
                + "Groundedness | Unanswerable | Abstention accuracy |\n|-|-|-|-|-|-|-|-|-|\n");
        answersOut.forEach((category, v) -> {
            var x = (Map<?, ?>) v;
            md.append("| ").append(category);
            for (String k : List.of("answerable", "correct", "correctness", "false_abstentions", "citation_precision",
                    "groundedness", "unanswerable", "abstention_accuracy")) {
                md.append(" | ").append(x.get(k) == null ? "-" : x.get(k));
            }
            md.append(" |\n");
        });
        md.append("\n## Labels not found in the index\n\n").append(missingLabels.isEmpty() ? "None.\n" : "");
        missingLabels.forEach(m -> md.append("- ").append(m).append('\n'));
        md.append("\n## Failures\n\n");
        ((List<?>) summary.get("failures")).forEach(w -> md.append("- ").append(w).append('\n'));
        md.append("\n## Per question\n\n| Question | Category | Rank kw/sem/hyb | Status | Correct | Hybrid top 3 | Cited |\n"
                + "|-|-|-|-|-|-|-|\n");
        for (var r : rows) {
            md.append("| ").append(r.get("id")).append(" | ").append(r.get("category")).append(" | ")
                    .append(r.get("keyword_rank")).append('/').append(r.get("semantic_rank")).append('/')
                    .append(r.get("hybrid_rank")).append(" | ").append(r.get("status")).append(" | ").append(r.get("correct"))
                    .append(" | ").append(r.get("hybrid_top3")).append(" | ").append(r.get("cited")).append(" |\n");
        }
        Files.writeString(dir.resolve("report.md"), md.toString());
        System.out.println("Held-out evaluation report: " + dir.toAbsolutePath().normalize().resolve("report.md"));
        System.out.println(md);
    }
}
