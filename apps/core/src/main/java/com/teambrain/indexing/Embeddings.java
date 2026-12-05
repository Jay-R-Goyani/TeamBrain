package com.teambrain.indexing;

import com.teambrain.documents.indexing.ChunkStore;
import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The configured embedding model, checked against the database column at startup. If the
 * dimensions don't match, or the provider is "none", embeddings are disabled and search runs on
 * keywords only (it says so in its response).
 */
@Service
public class Embeddings {

    private static final Logger log = LoggerFactory.getLogger(Embeddings.class);

    private final EmbeddingProvider provider;
    private final EmbeddingProperties props;
    private final MeterRegistry meters;
    private final Traces traces;
    private final boolean enabled;
    private final long minNanosBetweenCalls;
    private long nextCallAt;
    private static final Duration QUERY_DEADLINE = Duration.ofSeconds(2);
    private static final Duration SKIP_AFTER_FAILURE = Duration.ofSeconds(30);
    private volatile long skipUntil;
    private final ExecutorService queries = Executors.newVirtualThreadPerTaskExecutor();
    // user-facing query embeddings: not spaced like bulk indexing (that capped search at the indexing
    // rate), but bounded in flight, and cached briefly (one answer embeds its question several times)
    private static final int QUERY_CONCURRENCY = 16;
    private static final int QUERY_CACHE = 2000;
    private static final long QUERY_CACHE_NANOS = Duration.ofMinutes(10).toNanos();
    private final java.util.concurrent.Semaphore queryPermits = new java.util.concurrent.Semaphore(QUERY_CONCURRENCY);
    private record Cached(float[] vector, long at) {
    }
    private final java.util.Map<String, Cached> queryCache = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Cached> eldest) {
                    return size() > QUERY_CACHE;
                }
            });

    @PreDestroy
    void close() {
        queries.shutdownNow();
    }

    Embeddings(Optional<EmbeddingProvider> provider, EmbeddingProperties props, ChunkStore chunks, MeterRegistry meters,
            Traces traces) {
        this.traces = traces;
        this.provider = provider.orElse(null);
        this.props = props;
        this.meters = meters;
        this.minNanosBetweenCalls = props.requestsPerSecond() > 0 ? (long) (1e9 / props.requestsPerSecond()) : 0;
        int column = chunks.embeddingDimensions();
        if (this.provider == null) {
            log.info("Embeddings disabled (provider: {}): search uses keywords only", props.provider());
            enabled = false;
        } else if (this.provider.dimensions() != column) {
            log.error("Embeddings disabled: {} has {} dimensions but chunk.embedding has {}", this.provider.model(),
                    this.provider.dimensions(), column);
            enabled = false;
        } else {
            log.info("Embeddings: {} ({} dimensions)", this.provider.model(), column);
            enabled = true;
        }
    }

    public boolean enabled() {
        return enabled;
    }

    /** Stored with each vector; null when disabled. */
    public String model() {
        return enabled ? provider.model() : null;
    }

    public List<float[]> embedDocuments(List<String> texts) {
        var prefixed = new ArrayList<String>();
        texts.forEach(t -> prefixed.add(nz(props.documentPrefix()) + t));
        return call(prefixed, "document", true);
    }

    /**
     * The query's vector, or empty if embeddings are off, the provider failed, or it took longer
     * than {@code QUERY_DEADLINE}: a user waits for this, so search falls back to keywords rather
     * than wait for retries. After a failure the provider is skipped for a while (circuit breaker).
     */
    public Optional<float[]> embedQuery(String query) {
        try (var step = traces.step("embed query").tag("embedding.model", model())) {
            return embedQuery(query, step);
        }
    }

    private Optional<float[]> embedQuery(String query, Traces.Step step) {
        if (!enabled || System.nanoTime() < skipUntil) {
            step.tag("embedding.result", enabled ? "skipped" : "disabled");
            return Optional.empty();
        }
        String text = nz(props.queryPrefix()) + query;
        var hit = queryCache.get(text);
        if (hit != null && System.nanoTime() - hit.at() < QUERY_CACHE_NANOS) {
            meters.counter("teambrain.embeddings.query_cache", "result", "hit").increment();
            step.tag("embedding.result", "cache hit");
            return Optional.of(hit.vector());
        }
        Future<List<float[]>> job = queries.submit(traces.wrap(() -> {
            queryPermits.acquire();
            try {
                return call(List.of(text), "query", false);
            } finally {
                queryPermits.release();
            }
        }));
        try {
            float[] vector = job.get(QUERY_DEADLINE.toMillis(), TimeUnit.MILLISECONDS).getFirst();
            queryCache.put(text, new Cached(vector, System.nanoTime()));
            meters.counter("teambrain.embeddings.query_cache", "result", "miss").increment();
            step.tag("embedding.result", "computed");
            return Optional.of(vector);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            job.cancel(true);
            return Optional.empty();
        } catch (TimeoutException | ExecutionException e) {
            job.cancel(true);
            skipUntil = System.nanoTime() + SKIP_AFTER_FAILURE.toNanos();
            log.warn("Query embedding failed ({}); keyword-only search for {}", e.getClass().getSimpleName(),
                    SKIP_AFTER_FAILURE);
            meters.counter("teambrain.embeddings.query_fallbacks").increment();
            step.fail(e instanceof TimeoutException ? "timeout" : "failed").tag("embedding.result", "keyword fallback");
            return Optional.empty();
        }
    }

    private List<float[]> call(List<String> texts, String kind, boolean throttled) {
        if (!enabled) {
            throw new IllegalStateException("embeddings are disabled");
        }
        if (throttled) {
            throttle();
        }
        var sample = Timer.start(meters);
        String outcome = "ok";
        try {
            var vectors = provider.embed(texts);
            if (vectors.size() != texts.size()) {
                throw new IllegalStateException("provider returned " + vectors.size() + " vectors for " + texts.size() + " texts");
            }
            for (float[] v : vectors) {
                if (v.length != provider.dimensions()) {
                    throw new IllegalStateException("provider returned a " + v.length + "-dimension vector");
                }
            }
            return vectors;
        } catch (RuntimeException e) {
            outcome = "error";
            throw e;
        } finally {
            sample.stop(meters.timer("teambrain.embeddings", "kind", kind, "outcome", outcome));
        }
    }

    // spacing between bulk (indexing) calls: a slot is reserved under the lock, the wait happens outside it
    private void throttle() {
        if (minNanosBetweenCalls == 0) {
            return;
        }
        long slot;
        synchronized (this) {
            long now = System.nanoTime();
            slot = Math.max(now, nextCallAt);
            nextCallAt = slot + minNanosBetweenCalls;
        }
        long wait = slot - System.nanoTime();
        if (wait > 0) {
            try {
                Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
