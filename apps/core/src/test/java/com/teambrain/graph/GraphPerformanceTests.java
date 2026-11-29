package com.teambrain.graph;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.identity.IdentityImport;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.UserRef;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Graph extraction throughput and query latency on the Kayzen dataset (report only:
 * build/reports/graph-performance.txt). Run with {@code ./gradlew performanceTest --tests '*GraphPerformanceTests'}.
 */
@Tag("performance")
@IntegrationTest
@Import(ConnectorTestSupport.class)
class GraphPerformanceTests {

    static final Path REPORT = Path.of("build/reports/graph-performance.txt");

    @Autowired
    IdentityImport identity;
    @Autowired
    ConnectorService connectors;
    @Autowired
    IndexingService indexing;
    @Autowired
    GraphProcessing processing;
    @Autowired
    KnowledgeGraph graph;
    @Autowired
    ExpertFinder experts;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    JsonMapper json;

    @Test
    void measure() throws IOException {
        Path dir = KayzenData.dir();
        if (!Files.isRegularFile(dir.resolve("users.json"))) {
            Assumptions.abort("no Kayzen dataset at " + dir);
        }
        var data = new KayzenData(dir, "kayzen-perf", identity, connectors, json);
        indexing.enqueueMissing();
        indexing.drain();
        long documents = jdbc.sql("SELECT count(*) FROM document WHERE tenant_id = ? AND deleted_at IS NULL")
                .param(data.tenant).query(Long.class).single();

        long started = System.nanoTime();
        processing.drain();
        double seconds = (System.nanoTime() - started) / 1e9;
        var status = processing.status(data.tenant);

        UserRef engineer = new UserRef(data.tenant, data.userIds.get("ekbal.garg@kayzen.tech"));
        var atlas = graph.search(engineer, "Project Atlas", EntityType.PROJECT, 1).getFirst().id();
        var shaurya = graph.search(engineer, "Shaurya Loke", EntityType.PERSON, 1).getFirst().id();
        var questions = List.of("Who knows Kafka?", "Who can help debug Kafka consumer lag?", "Who worked on Project Atlas?",
                "Who knows Redis?", "Who is our Kubernetes expert?", "Who understands our payment flows?");

        var report = new StringBuilder();
        report.append("graph on ").append(Runtime.getRuntime().availableProcessors()).append(" CPUs, ")
                .append(System.getProperty("os.name")).append(", Testcontainers PostgreSQL 17\n");
        report.append(String.format(Locale.ROOT, "extraction: %d documents in %.1f s (%.0f docs/s); %s entities, %d "
                        + "relationships, %d evidence rows%n", documents, seconds, documents / seconds, status.entities(),
                status.relationships(), status.evidence()));
        report.append(time("expert search (6 questions)", 60, i -> experts.find(engineer, questions.get(i % questions.size()), 5)));
        report.append(time("entity detail (project)", 50, i -> graph.entity(engineer, atlas)));
        report.append(time("entity detail (person)", 50, i -> graph.entity(engineer, shaurya)));
        report.append(time("related projects", 50, i -> graph.related(engineer, atlas)));
        report.append(time("graph context for a question", 50,
                i -> graph.contextFor(engineer, "What technologies does Project Atlas use?", 3)));
        System.out.print(report);
        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, report);
    }

    private static String time(String label, int runs, IntFunction<Object> call) {
        for (int i = 0; i < 5; i++) {
            call.apply(i);
        }
        var ms = new ArrayList<Double>();
        for (int i = 0; i < runs; i++) {
            long t = System.nanoTime();
            call.apply(i);
            ms.add((System.nanoTime() - t) / 1e6);
        }
        ms.sort(Double::compare);
        return String.format(Locale.ROOT, "%-34s n=%d p50=%.1fms p95=%.1fms max=%.1fms%n", label, runs,
                ms.get(runs / 2), ms.get((int) Math.ceil(runs * 0.95) - 1), ms.getLast());
    }
}
