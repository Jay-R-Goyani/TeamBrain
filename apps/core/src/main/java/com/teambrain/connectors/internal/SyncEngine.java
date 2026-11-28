package com.teambrain.connectors.internal;

import com.teambrain.connectors.SyncResult;
import com.teambrain.connectors.SyncResult.SyncStats;
import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorException;
import com.teambrain.connectors.spi.DeletedDocument;
import com.teambrain.connectors.spi.SourceDocument;
import com.teambrain.connectors.spi.SyncContext;
import com.teambrain.connectors.spi.SyncCursor;
import com.teambrain.connectors.spi.SyncPage;
import com.teambrain.documents.DocumentDeletion;
import com.teambrain.documents.DocumentWrite;
import com.teambrain.documents.Documents;
import com.teambrain.documents.WriteOutcome;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.util.Collection;
import java.util.EnumMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;

/**
 * The sync loop shared by every connector:
 *
 * <pre>
 *   cursor = saved cursor
 *   repeat: page = connector.fetch(cursor)       (retried with backoff when retryable)
 *           store page.documents / page.deletions (version-guarded, idempotent)
 *           save page.next as the cursor
 *   until page.hasMore is false
 * </pre>
 *
 * Because the cursor is saved only after a page is fully stored, a crash replays at most one
 * page, which the version guard turns into no-ops. The caller must hold the connector's lock.
 */
@Component
public class SyncEngine {

    private static final Logger log = LoggerFactory.getLogger(SyncEngine.class);
    private static final int MAX_ERROR_LENGTH = 500;

    private final ConnectorRepository repository;
    private final Documents documents;
    private final ConnectorsProperties props;
    private final Clock clock;

    SyncEngine(ConnectorRepository repository, Documents documents, ConnectorsProperties props, Clock clock) {
        this.repository = repository;
        this.documents = documents;
        this.props = props;
        this.clock = clock;
    }

    public SyncResult run(ConnectorDefinition def, Connector connector, Collection<String> secretValues) {
        var counts = new EnumMap<WriteOutcome, Integer>(WriteOutcome.class);
        int pages = 0;
        int rejected = 0;
        var context = new SyncContext(def.id(), def.tenantSlug(), clock.instant());
        var cursor = new SyncCursor(repository.startRun(def.id()));
        log.info("Sync started: connector {} ({}) from cursor {}", def.name(), def.type(),
                cursor.isStart() ? "<start>" : "<saved>");
        try {
            while (true) {
                if (context.cancelled()) {
                    throw new InterruptedException("sync interrupted");
                }
                SyncPage page = fetchWithRetry(connector, cursor, context);
                for (SourceDocument doc : page.documents()) {
                    try {
                        counts.merge(documents.upsert(toWrite(def, doc)), 1, Integer::sum);
                    } catch (IllegalArgumentException e) {
                        // one malformed document (e.g. a bad ACL principal) shouldn't block the rest
                        rejected++;
                        log.warn("Rejected document {} from {}: {}", doc.externalId(), def.name(), e.getMessage());
                    }
                }
                for (DeletedDocument d : page.deletions()) {
                    counts.merge(documents.delete(new DocumentDeletion(def.tenantId(), def.id(), def.type(),
                            d.externalId(), d.version())), 1, Integer::sum);
                }
                pages++;
                cursor = page.next();
                repository.saveProgress(def.id(), cursor.value(), stats(pages, counts, rejected));
                if (!page.hasMore()) {
                    break;
                }
            }
            var result = new SyncResult(def.id(), SyncResult.Status.SUCCEEDED, stats(pages, counts, rejected), null);
            repository.finishRun(def.id(), result);
            log.info("Sync finished: connector {} {}", def.name(), result.stats().toMap());
            return result;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String error = sanitize(e, secretValues);
            var result = new SyncResult(def.id(), SyncResult.Status.FAILED, stats(pages, counts, rejected), error);
            repository.finishRun(def.id(), result);
            log.warn("Sync failed: connector {} after {} pages: {}", def.name(), pages, error);
            return result;
        }
    }

    private SyncPage fetchWithRetry(Connector connector, SyncCursor cursor, SyncContext context) throws Exception {
        int attempt = 0;
        while (true) {
            try {
                return connector.fetch(cursor, context);
            } catch (Exception e) {
                if (!retryable(e) || attempt >= props.pageRetries()) {
                    throw e;
                }
                attempt++;
                long wait = props.retryBackoff().toMillis() * (1L << (attempt - 1));
                log.info("Retrying page fetch ({}/{}) in {} ms: {}", attempt, props.pageRetries(), wait,
                        e.getClass().getSimpleName());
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

    private static DocumentWrite toWrite(ConnectorDefinition def, SourceDocument d) {
        return new DocumentWrite(def.tenantId(), def.tenantSlug(), def.id(), def.type(), d.externalId(), d.version(),
                d.title(), d.url(), d.docType(), d.updatedAt(), d.metadata(), d.acl(), d.content(), d.contentType());
    }

    private static SyncStats stats(int pages, Map<WriteOutcome, Integer> c, int rejected) {
        return new SyncStats(pages, c.getOrDefault(WriteOutcome.CREATED, 0), c.getOrDefault(WriteOutcome.UPDATED, 0),
                c.getOrDefault(WriteOutcome.DELETED, 0), c.getOrDefault(WriteOutcome.UNCHANGED, 0),
                c.getOrDefault(WriteOutcome.STALE, 0), rejected);
    }

    /** Error text for sync_cursor.last_error: type + message, secrets masked, length capped. */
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
