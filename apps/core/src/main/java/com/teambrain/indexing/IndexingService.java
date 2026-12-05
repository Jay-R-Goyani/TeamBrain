package com.teambrain.indexing;

import com.teambrain.documents.indexing.ChunkStore.NewChunk;
import com.teambrain.documents.indexing.ChunkStore;
import com.teambrain.documents.indexing.IndexingSource;
import com.teambrain.indexing.internal.Chunker;
import com.teambrain.indexing.internal.ContentExtractor;
import com.teambrain.indexing.internal.IndexStateRepository.Job;
import com.teambrain.indexing.internal.IndexStateRepository;
import com.teambrain.shared.ModelHttp.ModelException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Runs the pipeline for queued documents: load → extract → normalize → chunk → store chunks, then
 * (separately) embed chunks that have no vector from the current model. Embedding is its own
 * step so a model outage or a model change never blocks keyword search, and re-embedding is just
 * "chunks whose embedding_model isn't the current one".
 */
@Service
public class IndexingService {

    private static final Logger log = LoggerFactory.getLogger(IndexingService.class);

    private final IndexStateRepository state;
    private final IndexingSource source;
    private final ChunkStore chunks;
    private final ContentExtractor extractor;
    private final Embeddings embeddings;
    private final IndexingProperties props;
    private final EmbeddingProperties embeddingProps;
    private final MeterRegistry meters;
    private final Chunker chunker;

    IndexingService(IndexStateRepository state, IndexingSource source, ChunkStore chunks, ContentExtractor extractor,
            Embeddings embeddings, IndexingProperties props, EmbeddingProperties embeddingProps, MeterRegistry meters) {
        this.state = state;
        this.source = source;
        this.chunks = chunks;
        this.extractor = extractor;
        this.embeddings = embeddings;
        this.props = props;
        this.embeddingProps = embeddingProps;
        this.meters = meters;
        this.chunker = new Chunker(props.chunkTargetChars(), props.chunkMaxChars(), props.chunkOverlapChars(),
                props.chunkMinChars());
        meters.gauge("teambrain.indexing.queue_lag_seconds", state, s -> s.lagSeconds(null));
    }

    /** Processes one batch of due documents; returns how many were handled. */
    public int indexOnce() {
        var jobs = state.claim(props.batchSize(), props.lockTimeout(), props.maxAttempts());
        for (Job job : jobs) {
            process(job);
        }
        return jobs.size();
    }

    /** Embeds one batch of chunks missing a current-model vector; returns how many were embedded. */
    public int embedOnce() {
        if (!embeddings.enabled()) {
            return 0;
        }
        var pending = chunks.needingEmbedding(embeddings.model(), props.batchSize() * 4);
        int done = 0;
        for (int i = 0; i < pending.size(); i += batch()) {
            var slice = pending.subList(i, Math.min(pending.size(), i + batch()));
            var texts = new ArrayList<String>();
            slice.forEach(c -> {
                String header = Chunker.contextHeader(c.title(), c.heading());
                texts.add(header.isEmpty() ? c.content() : header + "\n\n" + c.content());
            });
            try {
                var vectors = embeddings.embedDocuments(texts);
                for (int j = 0; j < slice.size(); j++) {
                    chunks.setEmbedding(slice.get(j).chunkId(), vectors.get(j), embeddings.model());
                }
                done += slice.size();
                meters.counter("teambrain.indexing.chunks_embedded").increment(slice.size());
            } catch (ModelException e) {
                meters.counter("teambrain.indexing.embedding_failures").increment();
                if (e.retryable()) {
                    // provider down or busy (the client already retried): everything stays pending for the next round
                    log.warn("Embedding {} chunks failed: {}", slice.size(), e.getMessage());
                    break;
                }
                // the provider rejected this batch; find the chunks it can't take so they don't block the rest
                done += embedOneByOne(slice, texts);
            }
        }
        return done;
    }

    private int embedOneByOne(List<ChunkStore.PendingEmbedding> slice, List<String> texts) {
        int done = 0;
        for (int j = 0; j < slice.size(); j++) {
            var chunk = slice.get(j);
            try {
                chunks.setEmbedding(chunk.chunkId(), embeddings.embedDocuments(List.of(texts.get(j))).getFirst(),
                        embeddings.model());
                done++;
            } catch (ModelException e) {
                if (e.retryable()) {
                    break;
                }
                chunks.rejectEmbedding(chunk.chunkId(), embeddings.model());
                log.warn("Chunk {} can't be embedded by {} ({}); it stays keyword-searchable", chunk.chunkId(),
                        embeddings.model(), e.getMessage());
            }
        }
        return done;
    }

    /** Index and embed until the queue is empty (tests, tasks, the eval runner). */
    public void drain() {
        while (indexOnce() > 0) {
            // keep going
        }
        while (embedOnce() > 0) {
            // keep going
        }
    }

    public void enqueue(UUID tenantId, UUID documentId, long version) {
        state.enqueue(tenantId, documentId, version);
    }

    /** Re-queues every live document of a tenant (null = all tenants), indexed or not. */
    public int reindexAll(UUID tenantId) {
        return state.reindex(tenantId);
    }

    /** Queues live documents that have no indexing record yet; returns how many. */
    public int enqueueMissing() {
        return state.enqueueMissing();
    }

    public int retryFailed(UUID tenantId) {
        return state.retryFailed(tenantId);
    }

    public record Status(Map<String, Long> documents, long chunks, long embeddedChunks, long unembeddableChunks,
            String embeddingModel, double queueLagSeconds, List<IndexStateRepository.Failure> recentFailures) {
    }

    public Map<UUID, Map<String, Long>> countsByConnector(UUID tenantId) {
        return state.countsByConnector(tenantId);
    }

    public Status status(UUID tenantId) {
        var coverage = chunks.coverage(tenantId, embeddings.model() == null ? "" : embeddings.model());
        return new Status(state.counts(tenantId), coverage.chunks(), coverage.embedded(), coverage.rejected(),
                embeddings.model(),
                state.lagSeconds(tenantId), state.failures(tenantId, 20));
    }

    private void process(Job job) {
        long started = System.nanoTime();
        try {
            var found = source.find(job.tenantId(), job.documentId());
            if (found.isEmpty() || found.get().deleted()) {
                chunks.delete(job.tenantId(), job.documentId());
                state.markDeleted(job.tenantId(), job.documentId());
                return;
            }
            var doc = found.get();
            String note = null;
            String text;
            String used;
            if (doc.contentLength() > props.maxDocumentBytes()) {
                text = "";
                used = "skipped";
                note = "content larger than " + props.maxDocumentBytes() + " bytes: indexed by title only";
            } else {
                var extracted = extractor.extract(source.content(doc), doc.contentType());
                text = extracted.text();
                used = extracted.extractor();
                if (extracted.truncated()) {
                    note = "text cut at " + props.maxTextChars() + " characters";
                }
            }
            // tika, tika-ocr (scanned pages, images), text, unsupported, skipped, empty
            meters.counter("teambrain.indexing.extractions", "extractor", used).increment();
            var pieces = chunker.chunk(text);
            if (pieces.isEmpty()) {
                // nothing to read (image, empty file, too large): keep the title findable
                pieces = List.of(new Chunker.Chunk(0, null, doc.title() == null ? "(untitled)" : doc.title(), 0, 0));
                if (note == null) {
                    note = "no text extracted";
                }
            }
            var rows = new ArrayList<NewChunk>();
            for (var p : pieces) {
                rows.add(new NewChunk(p.ordinal(),
                        Chunker.key(doc.id(), p.ordinal(), Chunker.contextHeader(doc.title(), p.heading()), p.content()),
                        p.heading(), p.content(), p.start(), p.end(), Math.max(1, p.content().length() / 4)));
            }
            if (!chunks.replace(doc.tenantId(), doc.id(), doc.version(), doc.title(), rows)) {
                state.requeue(job.documentId());  // changed or deleted while we worked
                return;
            }
            state.indexed(doc.id(), doc.version(), rows.size(), text.length(), used, note);
            meters.counter("teambrain.indexing.documents", "outcome", "indexed").increment();
            meters.timer("teambrain.indexing.duration").record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        } catch (RuntimeException | StackOverflowError e) {
            boolean giveUp = job.attempts() >= props.maxAttempts();
            var next = Instant.now().plus(props.retryBackoff().multipliedBy(1L << Math.min(job.attempts() - 1, 10)));
            // type and message only: messages from the extractor never contain document text
            state.failed(job.documentId(), e.getClass().getSimpleName() + ": " + e.getMessage(), giveUp, next);
            meters.counter("teambrain.indexing.documents", "outcome", giveUp ? "failed" : "retry").increment();
            log.warn("Indexing document {} failed (attempt {}/{}{}): {}", job.documentId(), job.attempts(),
                    props.maxAttempts(), giveUp ? ", giving up" : "", e.getClass().getSimpleName());
        }
    }

    private int batch() {
        return Math.max(1, embeddingProps.batchSize());
    }
}
