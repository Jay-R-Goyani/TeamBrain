package com.teambrain.agents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.IntegrationTest;
import com.teambrain.agents.ActionService.ActionView;
import com.teambrain.agents.internal.ActionRepository.EvidenceRef;
import com.teambrain.agents.internal.Payloads;
import com.teambrain.audit.AuditLog;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.Documents;
import com.teambrain.graph.GraphProcessing;
import com.teambrain.identity.IdentityImport;
import com.teambrain.indexing.IndexingService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The approval lifecycle: explicit, scoped to a payload, once, audited, tenant- and owner-bound. */
@IntegrationTest
@Import(ConnectorTestSupport.class)
class ActionTests {

    @Autowired
    IdentityImport identity;
    @Autowired
    Documents documents;
    @Autowired
    IndexingService indexing;
    @Autowired
    GraphProcessing processing;
    @Autowired
    AgentService agent;
    @Autowired
    ActionService actions;
    @Autowired
    AuditLog audit;
    @Autowired
    JdbcClient jdbc;

    AgentWorld w;

    @BeforeEach
    void setUp() {
        w = new AgentWorld(identity, documents, indexing, processing, jdbc);
    }

    ActionView propose(String first) {
        var user = w.a.user(first);
        UUID task = jdbc.sql("INSERT INTO agent_task (tenant_id, user_id, request, intent, status) VALUES (?, ?, 'test', 'test', 'completed') RETURNING id")
                .params(w.a.id, user.ref().userId()).query(UUID.class).single();
        return actions.propose(user, task, null, null, "create_jira_issue", "Create Jira issue: test", "because", "one issue",
                Map.of("summary", "Fix the nightly run", "description", "It is late.", "priority", "High"),
                List.of(new EvidenceRef(w.a.doc("rep-status"), "Reporting Pipeline delay — status update")));
    }

    List<String> auditActions(UUID tenant) {
        return audit.recent(tenant, null, 200).stream().map(AuditLog.Entry::action).toList();
    }

    @Test
    void approvalExecutesExactlyThePayloadSeenAndIsSimulatedAndAudited() {
        var aadi = w.a.user("aadi");
        var proposed = propose("aadi");
        assertThat(proposed.status()).isEqualTo("awaiting_approval");
        assertThat(proposed.payload()).containsEntry("issueType", "Task").containsEntry("priority", "High");
        var done = actions.approve(aadi, false, proposed.id(), proposed.payloadHash());
        assertThat(done.status()).isEqualTo("completed");
        assertThat(done.executionMode()).isEqualTo("simulated");
        assertThat(done.result()).containsEntry("mode", "simulated").containsKey("issueKey");
        assertThat(done.result().get("note").toString()).contains("SIMULATED");
        assertThat(done.approvedBy()).isEqualTo("Aadi Naik");
        assertThat(auditActions(w.a.id)).contains("action.proposed", "action.approved", "action.executed");
        // the audit trail carries ids and hashes, not the ticket text
        assertThat(audit.recent(w.a.id, "action.approved", 5).getFirst().details().toString()).doesNotContain("nightly run");
    }

    @Test
    void anEditedPayloadInvalidatesTheApprovalInFlight() {
        var aadi = w.a.user("aadi");
        var proposed = propose("aadi");
        String seen = proposed.payloadHash();
        var edited = actions.edit(aadi, false, proposed.id(), Map.of("summary", "Fix the nightly run today", "description", "It is late.",
                "priority", "High"));
        assertThat(edited.status()).isEqualTo("awaiting_approval");
        assertThat(edited.payloadHash()).isNotEqualTo(seen);
        assertThatThrownBy(() -> actions.approve(aadi, false, proposed.id(), seen)).isInstanceOf(ActionService.Conflict.class)
                .hasMessageContaining("changed");
        assertThat(actions.find(aadi, false, proposed.id()).orElseThrow().status()).isEqualTo("awaiting_approval");
        assertThat(actions.approve(aadi, false, proposed.id(), edited.payloadHash()).status()).isEqualTo("completed");
        assertThat(auditActions(w.a.id)).contains("action.payload_edited");
    }

    @Test
    void invalidPayloadsAreRefused() {
        var aadi = w.a.user("aadi");
        var proposed = propose("aadi");
        assertThatThrownBy(() -> actions.edit(aadi, false, proposed.id(), Map.of("summary", "x", "description", "y", "assignee", "ceo")))
                .isInstanceOf(Payloads.InvalidPayload.class);
        assertThatThrownBy(() -> actions.edit(aadi, false, proposed.id(), Map.of("description", "y")))
                .isInstanceOf(Payloads.InvalidPayload.class).hasMessageContaining("summary");
    }

    @Test
    void onlyTheRequesterOrTheirWorkspaceAdminMayDecide() {
        var proposed = propose("aadi");
        // another employee: as absent as another tenant's action
        assertThatThrownBy(() -> actions.approve(w.a.user("shaurya"), false, proposed.id(), proposed.payloadHash()))
                .isInstanceOf(ActionService.NotFound.class);
        assertThatThrownBy(() -> actions.approve(w.b.user("bea"), true, proposed.id(), proposed.payloadHash()))
                .isInstanceOf(ActionService.NotFound.class);
        assertThat(actions.find(w.a.user("shaurya"), false, proposed.id())).isEmpty();
        assertThat(actions.find(w.b.user("bea"), true, proposed.id())).isEmpty();
        assertThat(actions.find(w.a.user("aadi"), false, proposed.id()).orElseThrow().status()).isEqualTo("awaiting_approval");
        // the workspace admin of the same tenant may decide, but this one can't read the source the
        // draft came from: the payload stays hidden from them and they can't approve what they can't see
        var isha = w.a.user("isha");
        var seen = actions.find(isha, true, proposed.id()).orElseThrow();
        assertThat(seen.payload()).isEmpty();
        assertThat(seen.title()).isEqualTo("Proposed action (hidden)");
        assertThat(seen.evidence()).isEmpty();
        assertThat(seen.payloadHash()).isNull();
        assertThat(seen.canDecide()).isFalse();
        assertThat(seen.toString()).doesNotContain("Fix the nightly run").doesNotContain("Reporting Pipeline delay");
        assertThatThrownBy(() -> actions.approve(isha, true, proposed.id(), proposed.payloadHash()))
                .isInstanceOf(ActionService.NotAllowed.class);
        assertThat(actions.find(w.a.user("aadi"), false, proposed.id()).orElseThrow().status()).isEqualTo("awaiting_approval");
        // rejecting reveals nothing, so they may still clear it
        var decided = actions.reject(isha, true, proposed.id(), "not now");
        assertThat(decided.status()).isEqualTo("rejected");
    }

    @Test
    void aProposalDraftedFromADocumentTheRequesterLostAccessToIsHidden() {
        var aadi = w.a.user("aadi");
        var proposed = propose("aadi");
        assertThat(actions.find(aadi, false, proposed.id()).orElseThrow().payload()).containsKey("summary");
        // the source makes the status update HR-only (a newer version with a narrower ACL)
        w.a.write("rep-status", "Reporting Pipeline delay — status update", "project_note", "ishwar", Map.of(),
                "Moved to the HR space.", "hr");
        var hidden = actions.find(aadi, false, proposed.id()).orElseThrow();
        assertThat(hidden.payload()).isEmpty();
        assertThat(hidden.evidence()).isEmpty();
        assertThatThrownBy(() -> actions.approve(aadi, false, proposed.id(), proposed.payloadHash()))
                .isInstanceOf(ActionService.NotAllowed.class);
    }

    @Test
    void anActionExecutesAtMostOnceEvenUnderConcurrentApprovals() throws Exception {
        var aadi = w.a.user("aadi");
        var proposed = propose("aadi");
        int threads = 6;
        var ready = new CountDownLatch(threads);
        var go = new CountDownLatch(1);
        var completed = new AtomicInteger();
        var conflicts = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        actions.approve(aadi, false, proposed.id(), proposed.payloadHash());
                        completed.incrementAndGet();
                    } catch (ActionService.Conflict e) {
                        conflicts.incrementAndGet();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            ready.await(10, TimeUnit.SECONDS);
            go.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(completed.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(threads - 1);
        assertThat(audit.recent(w.a.id, "action.executed", 50).stream().filter(e -> proposed.id().toString().equals(e.subjectId())))
                .hasSize(1);
        // a later approval of a completed action is a conflict too, with the final state attached
        assertThatThrownBy(() -> actions.approve(aadi, false, proposed.id(), proposed.payloadHash()))
                .isInstanceOf(ActionService.Conflict.class)
                .satisfies(e -> assertThat(((ActionService.Conflict) e).current().status()).isEqualTo("completed"));
    }

    @Test
    void rejectedCancelledAndExpiredProposalsCantBeApproved() {
        var aadi = w.a.user("aadi");
        var rejected = propose("aadi");
        assertThat(actions.reject(aadi, false, rejected.id(), "no").status()).isEqualTo("rejected");
        assertThatThrownBy(() -> actions.approve(aadi, false, rejected.id(), rejected.payloadHash())).isInstanceOf(ActionService.Conflict.class);
        var cancelled = propose("aadi");
        assertThat(actions.cancel(aadi, false, cancelled.id()).status()).isEqualTo("cancelled");
        var expired = propose("aadi");
        jdbc.sql("UPDATE agent_action SET expires_at = now() - interval '1 minute' WHERE id = ?").param(expired.id()).update();
        assertThatThrownBy(() -> actions.approve(aadi, false, expired.id(), expired.payloadHash())).isInstanceOf(ActionService.Conflict.class);
        actions.expire();
        assertThat(actions.find(aadi, false, expired.id()).orElseThrow().status()).isEqualTo("expired");
        assertThat(actions.find(aadi, false, expired.id()).orElseThrow().canDecide()).isFalse();
        assertThat(auditActions(w.a.id)).contains("action.rejected", "action.cancelled", "action.expired");
        var counts = new HashMap<>(actions.countByStatus(w.a.id));
        assertThat(counts).containsEntry("rejected", 1L).containsEntry("cancelled", 1L).containsEntry("expired", 1L);
    }
}
