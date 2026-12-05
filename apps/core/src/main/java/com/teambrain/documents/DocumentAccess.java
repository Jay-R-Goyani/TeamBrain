package com.teambrain.documents;

import com.teambrain.documents.SourcePermissionCheck.Result;
import com.teambrain.documents.SourcePermissionCheck.Status;
import com.teambrain.documents.internal.DocumentReads;
import com.teambrain.permissions.AccessDecision;
import com.teambrain.permissions.AccessDecision.Reason;
import com.teambrain.permissions.AccessPolicy;
import com.teambrain.permissions.AccessPrincipals;
import com.teambrain.permissions.DocumentFacts;
import com.teambrain.permissions.EffectivePrincipals;
import com.teambrain.permissions.PermissionsProperties;
import com.teambrain.permissions.SecurityEvent;
import com.teambrain.permissions.UserRef;
import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/**
 * The only way to find out which documents a user may see. Two independent checks:
 *
 * <ul>
 *   <li>{@link #visibleDocuments}: the early filter. PostgreSQL matches the user's principals
 *       against each ACL inside the query, within the user's tenant, skipping deleted and
 *       quarantined documents.</li>
 *   <li>{@link #canRead}: the late check, for one document right before its content is used.
 *       Re-checks everything, and if the stored permissions are older than
 *       {@code teambrain.permissions.max-staleness} asks the source (with a timeout); any doubt
 *       denies.</li>
 * </ul>
 *
 * Any exception on the way is a denial.
 */
@Service
public class DocumentAccess {

    private static final Logger security = LoggerFactory.getLogger("teambrain.security");

    private final AccessPrincipals principals;
    private final DocumentReads reads;
    private final Documents documents;
    private final ObjectProvider<SourcePermissionCheck> sourceCheck;
    private final PermissionsProperties props;
    private final ApplicationEventPublisher events;
    private final MeterRegistry meters;
    private final Clock clock;
    private final ExecutorService checks = Executors.newVirtualThreadPerTaskExecutor();
    // late checks of a result page, in parallel (each may wait on a source)
    private final ExecutorService pages = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore checkSlots;
    private final Traces traces;

    DocumentAccess(AccessPrincipals principals, DocumentReads reads, Documents documents,
            ObjectProvider<SourcePermissionCheck> sourceCheck, PermissionsProperties props,
            ApplicationEventPublisher events, MeterRegistry meters, Clock clock, Traces traces) {
        this.traces = traces;
        this.principals = principals;
        this.reads = reads;
        this.documents = documents;
        this.sourceCheck = sourceCheck;
        this.props = props;
        this.events = events;
        this.meters = meters;
        this.clock = clock;
        this.checkSlots = new Semaphore(props.maxConcurrentSourceChecks());
    }

    public List<VisibleDocument> visibleDocuments(UserRef user, String titleFilter) {
        return visibleDocuments(user, titleFilter, props.maxVisibleResults());
    }

    public List<VisibleDocument> visibleDocuments(UserRef user, String titleFilter, int limit) {
        EffectivePrincipals who;
        try {
            who = principals.principalsOf(user);
        } catch (RuntimeException e) {
            security.warn("visibility denied: principals unavailable tenant={} user={} error={}", user.tenantId(),
                    user.userId(), e.getClass().getSimpleName());
            meters.counter("teambrain.permissions.visibility", "result", "error").increment();
            return List.of();
        }
        if (!who.active()) {
            meters.counter("teambrain.permissions.visibility", "result", "inactive_user").increment();
            return List.of();
        }
        var docs = reads.visible(user.tenantId(), who.principals(), titleFilter,
                Math.max(1, Math.min(limit, props.maxVisibleResults())));
        meters.counter("teambrain.permissions.visibility", "result", "ok").increment();
        return docs;
    }

    public AccessDecision canRead(UserRef user, UUID documentId) {
        AccessDecision decision;
        try {
            decision = decide(user, documentId);
        } catch (RuntimeException e) {
            security.warn("access denied: check failed tenant={} user={} document={} error={}", user.tenantId(),
                    user.userId(), documentId, e.getClass().getSimpleName());
            decision = AccessDecision.deny(Reason.ERROR);
        }
        meters.counter("teambrain.permissions.decisions", "outcome", decision.allowed() ? "granted" : "denied",
                "reason", decision.reason().name().toLowerCase()).increment();
        if (decision.allowed()) {
            security.debug("access granted reason={} tenant={} user={} document={}", decision.reason(),
                    user.tenantId(), user.userId(), documentId);
        } else {
            security.info("access denied reason={} tenant={} user={} document={}", decision.reason(),
                    user.tenantId(), user.userId(), documentId);
        }
        return decision;
    }

    private AccessDecision decide(UserRef user, UUID documentId) {
        EffectivePrincipals who = principals.principalsOf(user);
        Optional<DocumentPermissions> doc = who.active() ? reads.permissions(user.tenantId(), documentId) : Optional.empty();
        if (who.active() && doc.isEmpty() && reads.existsInAnotherTenant(user.tenantId(), documentId)) {
            security.warn("cross-tenant access attempt tenant={} user={} document={}", user.tenantId(), user.userId(),
                    documentId);
            events.publishEvent(new SecurityEvent(user.tenantId(), "user:" + user.userId(),
                    "access.cross_tenant_denied", "document", documentId.toString(), Map.of()));
            return AccessDecision.deny(Reason.TENANT_MISMATCH);
        }
        var facts = doc.map(DocumentAccess::facts).orElse(null);
        AccessDecision stored = AccessPolicy.decide(who, facts, clock.instant(), props.maxStaleness());
        if (stored.reason() != Reason.STALE) {
            return stored;
        }
        meters.counter("teambrain.permissions.stale").increment();
        return checkAtSource(who, doc.get());
    }

    private AccessDecision checkAtSource(EffectivePrincipals who, DocumentPermissions doc) {
        Result result = askAndApply(doc);
        switch (result.status()) {
            case UNSUPPORTED -> {
                return AccessDecision.deny(Reason.STALE_UNVERIFIABLE);
            }
            case UNAVAILABLE -> {
                return AccessDecision.deny("timeout".equals(result.detail()) ? Reason.SOURCE_TIMEOUT
                        : Reason.SOURCE_UNAVAILABLE);
            }
            default -> {
            }
        }
        var decision = AccessPolicy.afterSourceCheck(who, result.status() == Status.CURRENT, result.complete(),
                result.acl());
        if (decision.reason() == Reason.REVOKED_AT_SOURCE) {
            events.publishEvent(new SecurityEvent(doc.tenantId(), "system", "permissions.revoked_at_source",
                    "document", doc.id().toString(), Map.of("user", who.userId().toString())));
        }
        return decision;
    }

    // asks the source, then stores what it said: the new ACL, or a tombstone
    private Result askAndApply(DocumentPermissions doc) {
        try (var step = traces.step("source permission check").tag("permissions.source", doc.source())) {
            var result = askAndApply(doc, step);
            step.tag("permissions.result", result.status().name().toLowerCase());
            if (result.status() == Status.UNAVAILABLE) {
                step.fail(String.valueOf(result.detail()));
            }
            return result;
        }
    }

    private Result askAndApply(DocumentPermissions doc, Traces.Step step) {
        var checker = sourceCheck.getIfAvailable();
        if (checker == null || doc.connectorId() == null) {
            return Result.unsupported();
        }
        if (!checkSlots.tryAcquire()) {
            return Result.unavailable("too many concurrent source checks");
        }
        var sample = Timer.start(meters);
        Future<Result> task;
        try {
            // the slot is held until the call really ends, timed out or not, so the cap limits load on the
            // source. The answer is stored by the task itself: a check that misses the caller's timeout still
            // refreshes the document for the next request (up to the background limit)
            task = checks.submit(traces.wrap(() -> {
                try {
                    return apply(doc, checker.check(doc.tenantId(), doc.connectorId(), doc.externalId()));
                } finally {
                    checkSlots.release();
                }
            }));
        } catch (RuntimeException e) {
            checkSlots.release();
            return Result.unavailable("couldn't start the source check");
        }
        var timeout = props.sourceCheckTimeout(doc.source());
        step.tag("permissions.timeout_ms", timeout.toMillis());
        Result result;
        try {
            result = task.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            finishInBackground(task, timeout);
            result = Result.unavailable("timeout");
            security.warn("source check failed document={} connector={} detail=timeout", doc.id(), doc.connectorId());
            events.publishEvent(new SecurityEvent(doc.tenantId(), "system", "permissions.source_check_failed",
                    "document", doc.id().toString(), Map.of("detail", "timeout")));
        } catch (ExecutionException e) {
            result = Result.unavailable(e.getCause().getClass().getSimpleName());
            security.warn("source check failed document={} connector={} detail={}", doc.id(), doc.connectorId(),
                    result.detail());
            events.publishEvent(new SecurityEvent(doc.tenantId(), "system", "permissions.source_check_failed",
                    "document", doc.id().toString(), Map.of("detail", result.detail())));
        } catch (InterruptedException e) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            result = Result.unavailable("interrupted");
        }
        sample.stop(meters.timer("teambrain.permissions.source_checks", "result",
                result.status() == Status.UNAVAILABLE && "timeout".equals(result.detail()) ? "timeout"
                        : result.status().name().toLowerCase()));
        return result;
    }

    // lets a slow check finish and store its answer, but no longer than the background limit
    private void finishInBackground(Future<Result> task, Duration waited) {
        long left = Math.max(0, props.sourceCheckBackgroundLimit().minus(waited).toMillis());
        try {
            checks.submit(() -> {
                try {
                    task.get(left, TimeUnit.MILLISECONDS);
                } catch (TimeoutException | InterruptedException e) {
                    task.cancel(true);
                } catch (ExecutionException e) {
                    // already counted by the caller as a timeout
                }
                return null;
            });
        } catch (RuntimeException e) {
            task.cancel(true);
        }
    }

    private Result apply(DocumentPermissions doc, Result result) {
        switch (result.status()) {
            case UNAVAILABLE -> {
                security.warn("source check failed document={} connector={} detail={}", doc.id(), doc.connectorId(),
                        result.detail());
                events.publishEvent(new SecurityEvent(doc.tenantId(), "system", "permissions.source_check_failed",
                        "document", doc.id().toString(), Map.of("detail", String.valueOf(result.detail()))));
            }
            case GONE -> {
                documents.deleteChecked(doc.tenantId(), doc.id());
                events.publishEvent(new SecurityEvent(doc.tenantId(), "system", "permissions.deleted_at_source",
                        "document", doc.id().toString(), Map.of()));
            }
            case CURRENT -> {
                if (documents.applyCheckedPermissions(doc.tenantId(), doc.tenantSlug(), doc.id(), result.acl(), result.complete(),
                        result.detail(), clock.instant())) {
                    events.publishEvent(new SecurityEvent(doc.tenantId(), "system", "permissions.changed_at_source",
                            "document", doc.id().toString(), Map.of("complete", result.complete())));
                }
            }
            case UNSUPPORTED -> {
            }
        }
        return result;
    }

    /**
     * {@link #canRead} for several documents at once, as a result page needs: documents whose
     * permissions must be re-checked at their source are checked in parallel, so a page costs one
     * source round trip rather than one per document. Same rules, same decisions.
     */
    public Map<UUID, AccessDecision> canReadAll(UserRef user, Collection<UUID> documentIds) {
        var ids = new LinkedHashSet<>(documentIds);
        ids.remove(null);
        var out = new LinkedHashMap<UUID, AccessDecision>();
        if (ids.size() <= 1) {
            ids.forEach(id -> out.put(id, canRead(user, id)));
            return out;
        }
        var futures = new LinkedHashMap<UUID, Future<AccessDecision>>();
        for (UUID id : ids) {
            futures.put(id, pages.submit(traces.wrap(() -> canRead(user, id))));
        }
        for (var e : futures.entrySet()) {
            try {
                out.put(e.getKey(), e.getValue().get());
            } catch (ExecutionException ex) {
                out.put(e.getKey(), AccessDecision.deny(Reason.ERROR));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                futures.values().forEach(f -> f.cancel(true));
                ids.forEach(id -> out.putIfAbsent(id, AccessDecision.deny(Reason.ERROR)));
                return out;
            }
        }
        return out;
    }

    /** Admin: permission metadata of a document (no content). */
    public Optional<DocumentPermissions> describe(UUID tenantId, UUID documentId) {
        return reads.permissions(tenantId, documentId);
    }

    /** Admin: ask the source now and store the answer, regardless of age. Empty if there's no such live document. */
    public Optional<Result> refreshFromSource(UUID tenantId, UUID documentId) {
        return reads.permissions(tenantId, documentId).filter(d -> !d.deleted()).map(this::askAndApply);
    }

    private static DocumentFacts facts(DocumentPermissions d) {
        return new DocumentFacts(d.id(), d.tenantId(), d.deleted(), "complete".equals(d.permissionState()), d.acl(),
                d.permissionsAsOf());
    }
}
