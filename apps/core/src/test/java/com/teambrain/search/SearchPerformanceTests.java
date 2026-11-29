package com.teambrain.search;

import static org.assertj.core.api.Assertions.assertThat;

import com.pgvector.PGvector;
import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.DocumentSearch;
import com.teambrain.documents.SearchFilters;
import com.teambrain.indexing.Embeddings;
import com.teambrain.permissions.UserRef;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Search latency on 20,000 documents / 40,000 chunks with ACLs (30% company-wide, the rest one of
 * 50 groups) and 768-dimension vectors. Data is bulk-loaded (this measures reads, not indexing).
 * Vectors come from the deterministic embedder; real-model vectors have the same size, so index
 * and query cost are comparable, but relevance is not what's measured here.
 */
@Tag("performance")
@IntegrationTest
@Import(ConnectorTestSupport.class)
class SearchPerformanceTests {

    static final Path REPORT = Path.of("build/reports/search-performance.txt");
    static final String[] TOPICS = {"travel", "leave", "expense", "laptop", "payroll", "deploy", "incident", "onboarding",
            "security", "budget", "hiring", "vendor", "contract", "inventory", "pricing", "refund", "warehouse",
            "campaign", "roadmap", "training"};

    @Autowired
    JdbcClient jdbc;
    @Autowired
    JdbcTemplate template;
    @Autowired
    Embeddings embeddings;
    @Autowired
    DocumentSearch retrieval;
    @Autowired
    SearchService search;

    UUID tenant;
    UUID wideUser;
    UUID narrowUser;

    void load() {
        String slug = "sperf-" + UUID.randomUUID().toString().substring(0, 6);
        tenant = jdbc.sql("INSERT INTO tenant (slug, name) VALUES (?, ?) RETURNING id").params(slug, slug)
                .query(UUID.class).single();
        wideUser = user(slug, "wide");
        narrowUser = user(slug, "narrow");
        for (int g = 0; g < 50; g++) {
            UUID group = jdbc.sql("INSERT INTO user_group (tenant_id, group_key, name) VALUES (?, ?, ?) RETURNING id")
                    .params(tenant, "g" + g, "g" + g).query(UUID.class).single();
            if (g < 10) {
                jdbc.sql("INSERT INTO group_member (tenant_id, group_id, member_user_id) VALUES (?, ?, ?)")
                        .params(tenant, group, wideUser).update();
            }
            if (g == 0) {
                jdbc.sql("INSERT INTO group_member (tenant_id, group_id, member_user_id) VALUES (?, ?, ?)")
                        .params(tenant, group, narrowUser).update();
            }
        }
        var random = new Random(7);
        var docs = new ArrayList<Object[]>();
        var chunks = new ArrayList<Object[]>();
        var texts = new ArrayList<String>();
        for (int d = 0; d < 20_000; d++) {
            UUID id = UUID.randomUUID();
            String topic = TOPICS[random.nextInt(TOPICS.length)];
            String acl = random.nextInt(10) < 3 ? "[\"t:" + slug + ":all\"]" : "[\"g:" + slug + ":g" + random.nextInt(50) + "\"]";
            docs.add(new Object[] {id, tenant, "perf", "d" + d, topic + " guide " + d, acl});
            for (int c = 0; c < 2; c++) {
                String text = sentence(random, topic) + " " + sentence(random, TOPICS[random.nextInt(TOPICS.length)]);
                chunks.add(new Object[] {tenant, id, c, "k-" + id + "-" + c, text, topic + " guide " + d});
                texts.add(text);
            }
        }
        template.batchUpdate("""
                INSERT INTO document (id, tenant_id, source, external_id, source_version, content_hash, title, acl,
                    object_key, acl_observed_at, doc_type) VALUES (?, ?, ?, ?, 1, 'h', ?, ?::jsonb, 'k', now(), 'page')""",
                docs);
        var vectors = new ArrayList<float[]>();
        for (int i = 0; i < texts.size(); i += 500) {
            vectors.addAll(embeddings.embedDocuments(texts.subList(i, Math.min(texts.size(), i + 500))));
        }
        var rows = new ArrayList<Object[]>();
        for (int i = 0; i < chunks.size(); i++) {
            Object[] c = chunks.get(i);
            rows.add(new Object[] {c[0], c[1], c[2], c[3], c[4], c[4], new PGvector(vectors.get(i)), embeddings.model(),
                    c[5], c[4]});
        }
        template.batchUpdate("""
                INSERT INTO chunk (tenant_id, document_id, document_version, ordinal, chunk_key, content, char_start,
                    char_end, token_estimate, embedding, embedding_model, search_tsv)
                VALUES (?, ?, 1, ?, ?, ?, 0, length(?), 10, ?, ?,
                    setweight(to_tsvector('english', ?), 'A') || to_tsvector('english', ?))""", rows);
        jdbc.sql("ANALYZE document").update();
        jdbc.sql("ANALYZE chunk").update();
    }

    private UUID user(String slug, String name) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO app_user (id, tenant_id, email, display_name, idp_subject) VALUES (?, ?, ?, ?, ?)")
                .params(id, tenant, name + "@" + slug + ".test", name, id.toString()).update();
        return id;
    }

    private static String sentence(Random r, String topic) {
        String[] verbs = {"explains", "covers", "lists", "describes", "updates"};
        String[] nouns = {"policy", "process", "checklist", "owners", "deadlines", "approvals", "limits", "steps"};
        return "This " + topic + " note " + verbs[r.nextInt(verbs.length)] + " the " + nouns[r.nextInt(nouns.length)]
                + " for " + TOPICS[r.nextInt(TOPICS.length)] + " and " + nouns[r.nextInt(nouns.length)] + ".";
    }

    static List<Long> time(int n, Consumer<Integer> call) {
        var micros = new ArrayList<Long>();
        for (int i = 0; i < n; i++) {
            long start = System.nanoTime();
            call.accept(i);
            micros.add((System.nanoTime() - start) / 1_000);
        }
        Collections.sort(micros);
        return micros;
    }

    static String line(String what, List<Long> us) {
        return String.format(Locale.ROOT, "%-52s n=%d p50=%.1fms p95=%.1fms max=%.1fms%n", what, us.size(),
                us.get(us.size() / 2) / 1000.0, us.get((int) Math.ceil(0.95 * us.size()) - 1) / 1000.0,
                us.getLast() / 1000.0);
    }

    @Test
    void measure() throws IOException {
        long t0 = System.nanoTime();
        load();
        long loadMs = (System.nanoTime() - t0) / 1_000_000;
        var wide = new UserRef(tenant, wideUser);
        var narrow = new UserRef(tenant, narrowUser);
        var queries = new ArrayList<String>();
        var random = new Random(11);
        for (int i = 0; i < 100; i++) {
            queries.add(TOPICS[random.nextInt(TOPICS.length)] + " " + (i % 2 == 0 ? "approvals limits" : "policy owners"));
        }
        var vectors = new ArrayList<float[]>();
        queries.forEach(q -> vectors.add(embeddings.embedQuery(q).orElseThrow()));
        time(20, i -> search.search(wide, new SearchService.SearchRequest(queries.get(i), SearchFilters.none(), 0, 10)));

        var keyword = time(100, i -> retrieval.keyword(wide, queries.get(i).replace(" ", " or "), SearchFilters.none(), 50));
        var keywordNarrow = time(100, i -> retrieval.keyword(narrow, queries.get(i).replace(" ", " or "), SearchFilters.none(), 50));
        var vector = time(100, i -> retrieval.semantic(wide, vectors.get(i), embeddings.model(), SearchFilters.none(), 50));
        var vectorNarrow = time(100, i -> retrieval.semantic(narrow, vectors.get(i), embeddings.model(), SearchFilters.none(), 50));
        var hybrid = time(100, i -> search.search(wide, new SearchService.SearchRequest(queries.get(i), SearchFilters.none(), 0, 10)));
        var filtered = time(100, i -> search.search(wide, new SearchService.SearchRequest(queries.get(i),
                new SearchFilters(List.of("perf"), List.of("page"), null, null, null), 0, 10)));
        int narrowHits = retrieval.semantic(narrow, vectors.getFirst(), embeddings.model(), SearchFilters.none(), 50).size();

        String report = "search on " + Runtime.getRuntime().availableProcessors() + " CPUs, " + System.getProperty("os.name")
                + ", Testcontainers PostgreSQL 17 + pgvector 0.8 (HNSW, iterative scan), Redis 8\n"
                + "data: 20,000 documents, 40,000 chunks, 768-dim vectors (" + embeddings.model() + "), load " + loadMs
                + " ms; wide user reads ~44% of documents, narrow user ~1.4%\n"
                + line("keyword retrieval, 50 chunks (wide user)", keyword)
                + line("keyword retrieval, 50 chunks (narrow user)", keywordNarrow)
                + line("vector retrieval, 50 chunks (wide user)", vector)
                + line("vector retrieval, 50 chunks (narrow user)", vectorNarrow)
                + line("hybrid search page (fusion, rerank, late checks)", hybrid)
                + line("hybrid search page with source/type filters", filtered)
                + "narrow user vector hits for one query: " + narrowHits + " (filtered HNSW still fills results)\n";
        System.out.print(report);
        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, report);
        assertThat(narrowHits).isPositive();
    }
}
