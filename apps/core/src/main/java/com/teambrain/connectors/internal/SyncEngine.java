package com.teambrain.connectors.internal;

import com.teambrain.connectors.SyncResult.SyncStats;
import com.teambrain.connectors.SyncResult;
import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorException;
import com.teambrain.connectors.spi.DeletedDocument;
import com.teambrain.connectors.spi.SourceDocument;
import com.teambrain.connectors.spi.SyncContext;
import com.teambrain.connectors.spi.SyncCursor;
import com.teambrain.connectors.spi.SyncPage.SweepScope;
import com.teambrain.connectors.spi.SyncPage;
import com.teambrain.documents.DocumentDeletion;
import com.teambrain.documents.DocumentWrite;
import com.teambrain.documents.Documents;
import com.teambrain.documents.WriteOutcome;
import com.teambrain.identity.SourceIdentities;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;
import tools.jackson.databind.json.JsonMapper;

/*
 * The loop every connector runs: fetch a page (with retries), store identities, documents and
 * deletions, save the cursor. A crash replays at most one page, which the version guard ignores.
 * Reconcile marks what it sees with the run id and sweeps the rest, but only if the pass
 * finishes. The caller holds the connector's lock.
 */
@Component
public class SyncEngine {

    private static final Logger log = LoggerFactory.getLogger(SyncEngine.class);
    private static final int MAX_ERROR_LENGTH = 500;

    private final ConnectorRepository repository;
    private final Documents documents;
    private final SourceIdentities identities;
    private final ConnectorsProperties props;
    private final MeterRegistry meters;
    private final JsonMapper json;
    private final Clock clock;

    SyncEngine(ConnectorRepository repository, Documents documents, SourceIdentities identities,
            ConnectorsProperties props, MeterRegistry meters, JsonMapper json, Clock clock) {
        this.repository = repository;
        this.documents = documents;
        this.identities = identities;
        this.props = props;
        this.meters = meters;
        this.json = json;
        this.clock = clock;
    }

    // what we keep in sync_cursor.reconcile_cursor while a reconcile pass is in progress
    record ReconcileState(String cursor, List<SweepScope> sweeps, boolean sawIdentities) {
    }

    private static final class Counts {
        final EnumMap<WriteOutcome, Integer> outcomes = new EnumMap<>(WriteOutcome.class);
        int pages;
        int rejected;
        int quarantined;
        int identities;
        int retries;
        int rateLimited;
        int swept;

        SyncStats stats() {
            return new SyncStats(pages, get(WriteOutcome.CREATED), get(WriteOutcome.UPDATED),
                    get(WriteOutcome.PERMISSIONS_UPDATED), get(WriteOutcome.DELETED) + swept,
                    get(WriteOutcome.UNCHANGED), get(WriteOutcome.STALE), rejected, quarantined, identities, retries,
                    rateLimited);
        }

        int get(WriteOutcome o) {
            return outcomes.getOrDefault(o, 0);
        }
    }

    public SyncResult run(ConnectorDefinition def, Connector connector, Collection<String> secretValues,
            boolean reconcile, String trigger) {
        return run(def, connector, secretValues, reconcile, trigger, false);
    }

    /**
     * {@code tracksPermissions}: an incremental run of this source sees every permission change,
     * so its success confirms all stored ACLs as of the run's start (reconcile always does).
     */
    public SyncResult run(ConnectorDefinition def, Connector connector, Collection<String> secretValues,
            boolean reconcile, String trigger, boolean tracksPermissions) {
        var start = repository.startRun(def.id(), reconcile);
        var hints = repository.pendingHints(def.id());
        repository.insertRun(start.runId(), def, reconcile, trigger);
        var context = new SyncContext(def.id(), def.tenantSlug(), clock.instant(),
                reconcile ? SyncContext.Mode.RECONCILE : SyncContext.Mode.INCREMENTAL, start.runId(), hints.hints());

        ReconcileState state = reconcile && start.cursor() != null
                ? json.readValue(start.cursor(), ReconcileState.class) : new ReconcileState(null, List.of(), false);
        var sweeps = new LinkedHashSet<>(state.sweeps());
        boolean sawIdentities = state.sawIdentities();
        var cursor = new SyncCursor(reconcile ? state.cursor() : start.cursor());
        var counts = new Counts();
        var timer = Timer.start(meters);
        log.info("{} sync started: {} ({}){}", reconcile ? "Reconcile" : "Incremental", def.name(), def.type(),
                hints.hints().isEmpty() ? "" : ", " + hints.hints().size() + " webhook hint(s)");
        try {
            while (true) {
                if (context.cancelled()) {
                    throw new InterruptedException("sync interrupted");
                }
                SyncPage page = fetchWithRetry(connector, cursor, context, counts, def.type());

                if (page.identities() != null && !page.identities().isEmpty()) {
                    var r = identities.apply(def.tenantId(), def.sourceKey(), page.identities(),
                            reconcile ? start.runId() : null);
                    counts.identities += r.users() + r.groups();
                    sawIdentities = true;
                }
                var seen = new ArrayList<String>(page.seen());
                // items the connector couldn't read: rejected, but they still exist, so not swept
                counts.rejected += page.skipped().size();
                page.skipped().stream().filter(id -> !id.isBlank()).forEach(seen::add);
                for (SourceDocument doc : page.documents()) {
                    seen.add(doc.externalId());
                    try {
                        WriteOutcome outcome = documents.upsert(toWrite(def, doc, context.startedAt()));
                        counts.outcomes.merge(outcome, 1, Integer::sum);
                        meters.counter("teambrain.connector.documents", "type", def.type(), "outcome",
                                outcome.name().toLowerCase()).increment();
                        if (!doc.permissionsComplete()) {
                            counts.quarantined++;
                        }
                    } catch (IllegalArgumentException e) {
                        // one bad document (e.g. a principal from another tenant) shouldn't stop the rest
                        counts.rejected++;
                        log.warn("Rejected document {} from {}: {}", doc.externalId(), def.name(), e.getMessage());
                    }
                }
                for (DeletedDocument d : page.deletions()) {
                    counts.outcomes.merge(documents.delete(new DocumentDeletion(def.tenantId(), def.id(), def.sourceKey(),
                            d.externalId(), d.version())), 1, Integer::sum);
                }
                if (reconcile) {
                    documents.markSeen(def.tenantId(), def.sourceKey(), seen, start.runId());
                }
                sweeps.addAll(page.sweeps());
                counts.pages++;
                cursor = page.next();
                String saved = reconcile
                        ? json.writeValueAsString(new ReconcileState(cursor.value(), List.copyOf(sweeps), sawIdentities))
                        : cursor.value();
                repository.saveProgress(def.id(), reconcile, saved, counts.stats());
                if (!page.hasMore()) {
                    break;
                }
            }
            for (SweepScope scope : sweeps) {
                counts.swept += documents.sweep(def.tenantId(), def.sourceKey(), def.id(), start.runId(),
                        scope.externalIdPrefix(), scope.notBefore());
            }
            if (reconcile && sawIdentities) {
                identities.sweep(def.tenantId(), def.sourceKey(), start.runId());
            }
            repository.markProcessed(hints.eventIds());
            // a rejected document kept its old ACL, so the run can't vouch for everything; a resumed
            // reconcile only vouches from when the pass first started
            if ((reconcile || tracksPermissions) && counts.rejected == 0) {
                repository.permissionsConfirmed(def.id(), repository.runStartedAt(start.runId()));
            }
            return finish(def, start.runId(), reconcile, counts, null, timer);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (e instanceof ConnectorException ce && ce.kind() == ConnectorException.Kind.AUTH) {
                repository.setAuthState(def.id(), "reauthorization_required");
            }
            return finish(def, start.runId(), reconcile, counts, sanitize(e, secretValues), timer);
        }
    }

    private SyncResult finish(ConnectorDefinition def, UUID runId, boolean reconcile, Counts counts,
            String error, Timer.Sample timer) {
        var status = error == null ? SyncResult.Status.SUCCEEDED : SyncResult.Status.FAILED;
        var result = new SyncResult(def.id(), runId, reconcile ? "reconcile" : "incremental", status, counts.stats(),
                error);
        repository.finishRun(def.id(), reconcile, result, props.reconcileRestartAfterFailures());
        var tags = List.of(Tag.of("type", def.type()),
                Tag.of("mode", result.mode()),
                Tag.of("status", status.name().toLowerCase()));
        timer.stop(meters.timer("teambrain.connector.sync", tags));
        if (error == null) {
            log.info("Sync finished: {} {} {}", def.name(), result.mode(), result.stats().toMap());
        } else {
            log.warn("Sync failed: {} {} after {} pages: {}", def.name(), result.mode(), counts.pages, error);
        }
        return result;
    }

    private SyncPage fetchWithRetry(Connector connector, SyncCursor cursor, SyncContext context, Counts counts,
            String type) throws Exception {
        int attempt = 0;
        while (true) {
            try {
                return connector.fetch(cursor, context);
            } catch (Exception e) {
                if (!retryable(e) || attempt >= props.pageRetries()) {
                    throw e;
                }
                attempt++;
                counts.retries++;
                long wait = props.retryBackoff().toMillis() * (1L << (attempt - 1));
                wait += ThreadLocalRandom.current().nextLong(Math.max(1, wait / 2)); // jitter
                if (e instanceof ConnectorException ce && ce.kind() == ConnectorException.Kind.RATE_LIMITED) {
                    counts.rateLimited++;
                    meters.counter("teambrain.connector.rate_limited", "type", type).increment();
                    if (ce.retryAfter() != null) {
                        wait = Math.max(ce.retryAfter().toMillis(), 0);
                    }
                }
                meters.counter("teambrain.connector.retries", "type", type).increment();
                log.info("Retrying page fetch ({}/{}) in {} ms: {}", attempt, props.pageRetries(), wait, e.getMessage());
                Thread.sleep(wait);
            }
        }
    }

    static boolean retryable(Exception e) {
        return (e instanceof ConnectorException ce && ce.retryable())
                || e instanceof UncheckedIOException
                || e instanceof TransientDataAccessException
                || (e instanceof SdkException sdk && sdk.retryable());
    }

    private static DocumentWrite toWrite(ConnectorDefinition def, SourceDocument d, Instant observed) {
        return new DocumentWrite(def.tenantId(), def.tenantSlug(), def.id(), def.sourceKey(), d.externalId(), d.version(),
                d.title(), d.url(), d.docType(), d.updatedAt(), d.metadata(), d.acl(), d.content(), d.contentType(),
                d.permissionsComplete(), d.permissionNote(), observed);
    }

    static String sanitize(Exception e, Collection<String> secretValues) {
        String message = e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "" : e.getMessage());
        for (String secret : secretValues) {
            if (secret != null && secret.length() >= 4) {
                message = message.replace(secret, "****");
            }
        }
        return message.length() > MAX_ERROR_LENGTH ? message.substring(0, MAX_ERROR_LENGTH) + "..." : message;
    }
}
