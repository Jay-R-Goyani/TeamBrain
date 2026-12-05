package com.teambrain.agents;

import com.teambrain.agents.internal.ActionRepository;
import com.teambrain.agents.internal.ActionRepository.Action;
import com.teambrain.agents.internal.ActionRepository.EvidenceRef;
import com.teambrain.agents.internal.Payloads;
import com.teambrain.audit.AuditLog;
import com.teambrain.identity.Users;
import com.teambrain.permissions.CurrentUsers.CurrentUser;
import com.teambrain.search.SearchService;
import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Actions an agent proposed and a person decides on. Rules that hold for every path in:
 * <ul>
 *   <li>The agent only ever creates a proposal ({@code awaiting_approval}); it can't approve or execute.</li>
 *   <li>Approval comes from an authenticated request by the person who asked (or their workspace
 *       admin) and names the hash of the payload they saw. A payload edited since is a different
 *       proposal, and the approval misses.</li>
 *   <li>Approval and execution are guarded status changes on one row: the second of two concurrent
 *       approvals finds the row already approved and does nothing.</li>
 *   <li>Execution runs through an executor for the action type, under a timeout, in the mode the
 *       deployment allows (simulated here); the result says which mode ran.</li>
 *   <li>Every transition is audited with ids and statuses, never with the payload text.</li>
 * </ul>
 */
@Service
public class ActionService {

    private static final Logger log = LoggerFactory.getLogger(ActionService.class);

    public static class NotFound extends RuntimeException {
        NotFound() {
            super("action not found");
        }
    }

    public static class NotAllowed extends RuntimeException {
        NotAllowed(String message) {
            super(message);
        }
    }

    /** The action isn't in a state that allows this; the current view is attached. */
    public static class Conflict extends RuntimeException {
        private final transient ActionView current;

        Conflict(String message, ActionView current) {
            super(message);
            this.current = current;
        }

        public ActionView current() {
            return current;
        }
    }

    public record ActionView(UUID id, UUID taskId, UUID conversationId, UUID messageId, String type, String label,
            String targetSystem, String risk, String title, String reason, String impact, Map<String, Object> payload,
            String payloadHash, List<EvidenceRef> evidence, String status, String approvedBy, Instant approvedAt,
            Instant executedAt, String executionMode, Map<String, Object> result, String error, Instant expiresAt,
            Instant createdAt, Instant updatedAt, boolean canDecide) {
    }

    private final ActionRepository actions;
    private final Map<String, ActionExecutor> executors = new HashMap<>();
    private final AuditLog audit;
    private final Users users;
    private final AgentProperties props;
    private final MeterRegistry meters;
    private final Clock clock;
    private final ExecutorService runner = Executors.newVirtualThreadPerTaskExecutor();
    private final Traces traces;
    private final SearchService search;

    // shown instead of a proposal drawn from documents the viewer can't read (now, or ever)
    static final String HIDDEN_TITLE = "Proposed action (hidden)";
    static final String HIDDEN_REASON = "This proposal is hidden because it was drafted from sources you can't open.";

    ActionService(ActionRepository actions, List<ActionExecutor> executors, AuditLog audit, Users users, AgentProperties props,
            MeterRegistry meters, Clock clock, SearchService search, Traces traces) {
        this.traces = traces;
        this.search = search;
        this.actions = actions;
        executors.forEach(e -> this.executors.put(e.type(), e));
        this.audit = audit;
        this.users = users;
        this.props = props;
        this.meters = meters;
        this.clock = clock;
        if (!"simulated".equals(props.actionMode()) && !"live".equals(props.actionMode())) {
            throw new IllegalStateException("teambrain.agents.action-mode must be 'simulated' or 'live'");
        }
    }

    @PreDestroy
    void close() {
        runner.shutdownNow();
    }

    /** Records a proposal for the requesting user; the payload is validated and hashed here. */
    public ActionView propose(CurrentUser user, UUID taskId, UUID conversationId, UUID messageId, String type, String title,
            String reason, String impact, Map<String, Object> payload, List<EvidenceRef> evidence) {
        var kind = Payloads.type(type);
        var clean = Payloads.validate(type, payload);
        String hash = Payloads.hash(clean);
        var tenant = user.ref().tenantId();
        UUID id = actions.create(tenant, taskId, conversationId, messageId, user.ref().userId(), kind, title, reason, impact, clean,
                hash, evidence == null ? List.of() : evidence, clock.instant().plus(props.actionExpiry()));
        audit.record(tenant, actor(user), "action.proposed", "action", id.toString(), Map.of("type", type, "task",
                taskId.toString(), "risk", kind.risk(), "evidence", evidence == null ? 0 : evidence.size()));
        meters.counter("teambrain.actions", "event", "proposed").increment();
        return view(user, false, actions.find(tenant, id).orElseThrow());
    }

    /** One of the caller's actions (an admin sees any action of the workspace). */
    public Optional<ActionView> find(CurrentUser user, boolean admin, UUID id) {
        return actions.find(user.ref().tenantId(), id).filter(a -> admin || a.requestedBy().equals(user.ref().userId()))
                .map(a -> view(user, admin, a));
    }

    public List<ActionView> inConversation(CurrentUser user, UUID conversationId) {
        return actions.byConversation(user.ref().tenantId(), user.ref().userId(), conversationId).stream()
                .map(a -> view(user, false, a)).toList();
    }

    public List<ActionView> ofTask(CurrentUser user, boolean admin, UUID taskId) {
        return actions.byTask(user.ref().tenantId(), taskId).stream().filter(a -> admin || a.requestedBy().equals(user.ref().userId()))
                .map(a -> view(user, admin, a)).toList();
    }

    public List<ActionView> pending(CurrentUser user, int limit) {
        return actions.pending(user.ref().tenantId(), user.ref().userId(), Math.min(Math.max(limit, 1), 50)).stream()
                .map(a -> view(user, false, a)).toList();
    }

    /** A new payload for a proposal still waiting: it goes back to the person for a fresh approval. */
    public ActionView edit(CurrentUser user, boolean admin, UUID id, Map<String, Object> payload) {
        var a = decidable(user, admin, id);
        var clean = Payloads.validate(a.type(), payload);
        String hash = Payloads.hash(clean);
        if (!actions.editPayload(a.tenantId(), id, clean, hash)) {
            throw new Conflict("the action is no longer awaiting approval", current(user, admin, id));
        }
        audit.record(a.tenantId(), actor(user), "action.payload_edited", "action", id.toString(), Map.of("type", a.type()));
        return current(user, admin, id);
    }

    /**
     * Approves exactly the payload with this hash and executes it. Two concurrent approvals: one claims
     * the row, the other gets a conflict with the current state.
     */
    public ActionView approve(CurrentUser user, boolean admin, UUID id, String payloadHash) {
        var a = decidable(user, admin, id);
        if (payloadHash == null || !payloadHash.equals(a.payloadHash())) {
            throw new Conflict("the payload changed since you looked at it; review it again", current(user, admin, id));
        }
        if (!actions.approve(a.tenantId(), id, user.ref().userId(), payloadHash)) {
            throw new Conflict("the action was already decided or has expired", current(user, admin, id));
        }
        audit.record(a.tenantId(), actor(user), "action.approved", "action", id.toString(), Map.of("type", a.type(),
                "payloadHash", payloadHash));
        meters.counter("teambrain.actions", "event", "approved").increment();
        execute(user, a.tenantId(), id);
        return current(user, admin, id);
    }

    public ActionView reject(CurrentUser user, boolean admin, UUID id, String reason) {
        var a = decidable(user, admin, id, false);
        if (!actions.close(a.tenantId(), id, "rejected", reason)) {
            throw new Conflict("the action is no longer awaiting approval", current(user, admin, id));
        }
        audit.record(a.tenantId(), actor(user), "action.rejected", "action", id.toString(), Map.of("type", a.type()));
        meters.counter("teambrain.actions", "event", "rejected").increment();
        return current(user, admin, id);
    }

    public ActionView cancel(CurrentUser user, boolean admin, UUID id) {
        var a = decidable(user, admin, id, false);
        if (!actions.close(a.tenantId(), id, "cancelled", null)) {
            throw new Conflict("the action is no longer awaiting approval", current(user, admin, id));
        }
        audit.record(a.tenantId(), actor(user), "action.cancelled", "action", id.toString(), Map.of("type", a.type()));
        return current(user, admin, id);
    }

    /** After a restart: an action left approved or executing by a stopped instance is failed, not left hanging. */
    @EventListener(ApplicationReadyEvent.class)
    void failInterrupted() {
        var stuck = actions.failStuck(props.executionTimeout().multipliedBy(3));
        if (!stuck.isEmpty()) {
            var perTenant = new HashMap<UUID, Integer>();
            stuck.forEach(t -> perTenant.merge(t, 1, Integer::sum));
            perTenant.forEach((tenant, n) -> audit.record(tenant, "system", "action.interrupted", "action", null, Map.of("count", n)));
            log.warn("Marked {} interrupted actions as failed", stuck.size());
        }
    }

    /** Proposals nobody decided on in time expire; checked every minute. */
    @Scheduled(fixedDelayString = "${teambrain.agents.expiry-check:PT60S}")
    public void expire() {
        var expired = actions.expire();
        if (!expired.isEmpty()) {
            var perTenant = new HashMap<UUID, Integer>();
            expired.forEach(t -> perTenant.merge(t, 1, Integer::sum));
            perTenant.forEach((tenant, n) -> audit.record(tenant, "system", "action.expired", "action", null, Map.of("count", n)));
            meters.counter("teambrain.actions", "event", "expired").increment(expired.size());
        }
    }

    public Map<String, Long> countByStatus(UUID tenantId) {
        return actions.countByStatus(tenantId);
    }

    private void execute(CurrentUser user, UUID tenantId, UUID id) {
        if (!actions.executing(tenantId, id)) {
            return;  // someone else is executing it: never twice
        }
        var a = actions.find(tenantId, id).orElseThrow();
        var executor = executors.get(a.type());
        String mode = executor == null ? props.actionMode() : executor.mode();
        long started = System.nanoTime();
        try (var step = traces.step("execute action").tag("action.type", a.type()).tag("action.mode", mode)) {
            execute(user, tenantId, id, a, executor, mode, started, step);
        }
    }

    private void execute(CurrentUser user, UUID tenantId, UUID id, ActionRepository.Action a, ActionExecutor executor,
            String mode, long started, Traces.Step step) {
        try {
            if (executor == null) {
                throw new IllegalStateException("no executor for " + a.type());
            }
            // the executor's own steps (a Jira call) stay part of the approval's trace
            var work = runner.submit(traces.wrap(() -> executor.execute(tenantId, id, a.payload())));
            var outcome = work.get(props.executionTimeout().toMillis(), TimeUnit.MILLISECONDS);
            step.tag("action.outcome", "executed");
            actions.completed(tenantId, id, outcome.mode(), outcome.result());
            audit.record(tenantId, actor(user), "action.executed", "action", id.toString(), Map.of("type", a.type(), "mode",
                    outcome.mode(), "durationMs", (System.nanoTime() - started) / 1_000_000));
            meters.counter("teambrain.actions", "event", "executed").increment();
        } catch (TimeoutException e) {
            step.fail("timeout");
            fail(user, tenantId, a, mode, "timed out after " + props.executionTimeout().toSeconds() + " s");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            step.fail("interrupted");
            fail(user, tenantId, a, mode, "interrupted");
        } catch (ExecutionException | RuntimeException e) {
            Throwable cause = e instanceof ExecutionException ee ? ee.getCause() : e;
            step.fail(cause instanceof ActionExecutor.Refused ? "refused" : cause.getClass().getSimpleName());
            fail(user, tenantId, a, mode, cause instanceof ActionExecutor.Refused r && r.getMessage() != null
                    ? clip(r.getMessage()) : cause.getClass().getSimpleName());
        }
    }

    private static String clip(String message) {
        return message.length() > 300 ? message.substring(0, 297) + "..." : message;
    }

    private void fail(CurrentUser user, UUID tenantId, Action a, String mode, String error) {
        log.warn("Action {} ({}) failed: {}", a.id(), a.type(), error);
        actions.failed(tenantId, a.id(), mode, error);
        audit.record(tenantId, actor(user), "action.failed", "action", a.id().toString(), Map.of("type", a.type(), "error", error));
        meters.counter("teambrain.actions", "event", "failed").increment();
    }

    private Action decidable(CurrentUser user, boolean admin, UUID id) {
        return decidable(user, admin, id, true);
    }

    // the requester or a workspace admin, and only while awaiting approval; approving or editing
    // needs the payload, so its sources must be readable (rejecting or withdrawing doesn't)
    private Action decidable(CurrentUser user, boolean admin, UUID id, boolean needsContent) {
        var a = actions.find(user.ref().tenantId(), id).orElseThrow(NotFound::new);
        if (!admin && !a.requestedBy().equals(user.ref().userId())) {
            // someone else's action: as absent as another tenant's
            throw new NotFound();
        }
        if (needsContent && !readable(user, a)) {
            // nobody approves a payload they aren't allowed to see
            throw new NotAllowed("this proposal was drafted from sources you can't open");
        }
        return a;
    }

    private ActionView current(CurrentUser user, boolean admin, UUID id) {
        return view(user, admin, actions.find(user.ref().tenantId(), id).orElseThrow(NotFound::new));
    }

    // a payload repeats what its sources said: the viewer must still be able to read every one of them
    private boolean readable(CurrentUser user, Action a) {
        var docs = new LinkedHashSet<UUID>();
        a.evidence().forEach(e -> docs.add(e.documentId()));
        return docs.isEmpty() || search.stillReadable(user.ref(), docs).containsAll(docs);
    }

    private ActionView view(CurrentUser user, boolean admin, Action a) {
        String approver = a.approvedBy() == null ? null
                : users.find(a.tenantId(), a.approvedBy()).map(Users.User::displayName).orElse("a removed user");
        if (!readable(user, a)) {
            return new ActionView(a.id(), a.taskId(), a.conversationId(), a.messageId(), a.type(), Payloads.type(a.type()).label(),
                    a.targetSystem(), a.risk(), HIDDEN_TITLE, HIDDEN_REASON, null, Map.of(), null, List.of(), a.status(),
                    approver, a.approvedAt(), a.executedAt(), a.executionMode(), a.result() == null ? null : Map.of(), null,
                    a.expiresAt(), a.createdAt(), a.updatedAt(), false);
        }
        boolean canDecide = "awaiting_approval".equals(a.status()) && (admin || a.requestedBy().equals(user.ref().userId()))
                && a.expiresAt().isAfter(clock.instant());
        return new ActionView(a.id(), a.taskId(), a.conversationId(), a.messageId(), a.type(), Payloads.type(a.type()).label(),
                a.targetSystem(), a.risk(), a.title(), a.reason(), a.impact(), a.payload(), a.payloadHash(), a.evidence(), a.status(),
                approver, a.approvedAt(), a.executedAt(), a.executionMode(), a.result(), a.error(), a.expiresAt(), a.createdAt(),
                a.updatedAt(), canDecide);
    }

    static String actor(CurrentUser user) {
        return "user:" + user.ref().userId();
    }
}
