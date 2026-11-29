package com.teambrain.graph;

import com.teambrain.documents.graph.GraphSource.Pending;
import com.teambrain.documents.graph.GraphSource;
import com.teambrain.graph.internal.GraphRepository;
import com.teambrain.graph.internal.GraphWriter;
import com.teambrain.identity.Users;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps the graph in step with the documents: each document indexed at a version the graph hasn't
 * seen is extracted again (its old evidence replaced in the same transaction, so a retry or a
 * second run changes nothing), deleted documents lose their evidence, and each tenant's people and
 * teams are refreshed from the directory.
 */
@Service
public class GraphProcessing {

    private static final Logger log = LoggerFactory.getLogger(GraphProcessing.class);

    private final GraphSource source;
    private final GraphRepository graph;
    private final GraphWriter writer;
    private final Users users;
    private final GraphProperties props;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;
    private final Clock clock;
    private final Map<UUID, Instant> directorySynced = new ConcurrentHashMap<>();

    GraphProcessing(GraphSource source, GraphRepository graph, GraphWriter writer, Users users, GraphProperties props,
            TransactionTemplate tx, MeterRegistry meters, Clock clock) {
        this.source = source;
        this.graph = graph;
        this.writer = writer;
        this.users = users;
        this.props = props;
        this.tx = tx;
        this.meters = meters;
        this.clock = clock;
    }

    /** Processes one batch of changed documents; returns how many were handled. */
    public int processOnce() {
        var batch = source.pending(GraphWriter.VERSION, props.maxAttempts(), props.batchSize());
        var byTenant = new LinkedHashMap<UUID, List<Pending>>();
        batch.forEach(p -> byTenant.computeIfAbsent(p.tenantId(), k -> new ArrayList<>()).add(p));
        byTenant.forEach((tenantId, documents) -> {
            syncDirectoryIfDue(tenantId);
            var session = writer.session(tenantId, users.directory(tenantId));
            for (var p : documents) {
                process(session, p);
            }
            tx.executeWithoutResult(s -> graph.collectGarbage(tenantId));
        });
        return batch.size();
    }

    /** Processes until nothing is left (tests, tasks). */
    public void drain() {
        while (processOnce() > 0) {
            // keep going
        }
    }

    /** People, teams and team membership from the directory, replaced as a whole. */
    public void syncDirectory(UUID tenantId) {
        var entries = users.directory(tenantId);
        tx.executeWithoutResult(s -> writer.directory(tenantId, entries));
        directorySynced.put(tenantId, clock.instant());
    }

    /** Everything in the tenant is extracted again on the next rounds (after an extractor change, say). */
    public int reprocess(UUID tenantId) {
        directorySynced.remove(tenantId);
        int n = graph.reprocess(tenantId);
        log.info("Queued {} documents for graph reprocessing", n);
        return n;
    }

    public record Status(Map<String, Long> entities, long relationships, long evidence, Map<String, Long> documents,
            Instant lastProcessedAt, String extractorVersion, long unresolvedMentions, List<Failure> recentFailures) {
    }

    public record Failure(UUID documentId, String error, Instant updatedAt) {
    }

    public Status status(UUID tenantId) {
        var s = graph.status(tenantId);
        var pending = source.pendingCount(tenantId, GraphWriter.VERSION, props.maxAttempts());
        var documents = new LinkedHashMap<>(s.documents());
        documents.put("pending", pending);
        return new Status(s.entities(), s.relationships(), s.evidence(), documents, s.lastProcessedAt(),
                GraphWriter.VERSION, s.unresolvedMentions(),
                s.failures().stream().map(f -> new Failure(f.documentId(), f.error(), f.updatedAt())).toList());
    }

    private void syncDirectoryIfDue(UUID tenantId) {
        Instant last = directorySynced.get(tenantId);
        if (last == null || last.plus(props.directoryRefresh()).isBefore(clock.instant())) {
            syncDirectory(tenantId);
        }
    }

    private void process(GraphWriter.Session session, Pending p) {
        long started = System.nanoTime();
        try {
            if (p.deleted()) {
                tx.executeWithoutResult(s -> {
                    graph.forgetDocument(p.tenantId(), p.documentId());
                    graph.deleted(p.tenantId(), p.documentId(), p.version(), GraphWriter.VERSION);
                });
                meters.counter("teambrain.graph.documents", "outcome", "deleted").increment();
                return;
            }
            tx.executeWithoutResult(s -> session.write(p.documentId(), p.version()));
            meters.counter("teambrain.graph.documents", "outcome", "processed").increment();
            meters.timer("teambrain.graph.duration").record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        } catch (RuntimeException e) {
            int attempt = graph.attempts(p.documentId()) + 1;
            var next = clock.instant().plus(props.retryBackoff().multipliedBy(1L << Math.min(attempt - 1, 10)));
            // type and message only; extraction errors never carry document text
            graph.failed(p.tenantId(), p.documentId(), p.version(), GraphWriter.VERSION,
                    e.getClass().getSimpleName() + ": " + e.getMessage(), next);
            meters.counter("teambrain.graph.documents", "outcome", attempt >= props.maxAttempts() ? "failed" : "retry")
                    .increment();
            log.warn("Graph extraction of document {} failed (attempt {}/{}): {}", p.documentId(), attempt,
                    props.maxAttempts(), e.getClass().getSimpleName());
        }
    }
}
