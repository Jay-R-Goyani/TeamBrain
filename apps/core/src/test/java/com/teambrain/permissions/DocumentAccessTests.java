package com.teambrain.permissions;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.audit.AuditLog;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.CreateConnector;
import com.teambrain.connectors.FakeConnectorFactory;
import com.teambrain.connectors.UpdateConnector;
import com.teambrain.connectors.spi.SourcePermissions;
import com.teambrain.documents.DocumentWrite;
import com.teambrain.documents.WriteOutcome;
import com.teambrain.identity.Tenants;
import com.teambrain.permissions.AccessDecision.Reason;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** visibleDocuments (early filter) and canRead (late check), including asking the source. */
class DocumentAccessTests extends PermissionTestSupport {

    static final AtomicLong VERSION = new AtomicLong(1_000);

    @Autowired
    ConnectorService connectors;

    @Autowired
    FakeConnectorFactory fake;

    @Autowired
    AuditLog audit;

    @Autowired
    Tenants tenants;

    @Test
    void earlyFilterReturnsExactlyTheReadableLiveDocumentsOfTheTenant() {
        var t = fixtures().tenant("da");
        t.group("eng").group("eng-data", "eng").group("hr").member("eng-data", "ana").member("hr", "hal").sync();
        UUID mine = t.doc("mine", t.u("ana"));
        UUID viaGroup = t.doc("group", t.g("eng"));
        UUID everyone = t.doc("everyone", t.all());
        UUID hrOnly = t.doc("hr", t.g("hr"));
        UUID nobody = t.doc("nobody");
        UUID quarantined = t.quarantined("quarantined");
        UUID deleted = t.doc("deleted", t.all());
        t.delete("deleted");

        var other = fixtures().tenant("db");
        other.group("eng").member("eng", "ana").sync();
        UUID otherTenants = other.doc("theirs", other.all(), other.g("eng"), other.u("ana"));

        assertThat(visible(t.ref("ana"))).containsExactlyInAnyOrder(mine, viaGroup, everyone)
                .doesNotContain(hrOnly, nobody, quarantined, deleted, otherTenants);
        assertThat(visible(t.ref("hal"))).containsExactlyInAnyOrder(everyone, hrOnly);
        for (UUID id : List.of(mine, viaGroup, everyone)) {
            assertThat(canRead(t.ref("ana"), id)).isTrue();
        }
        assertThat(access.canRead(t.ref("ana"), hrOnly).reason()).isEqualTo(Reason.NOT_IN_ACL);
        assertThat(access.canRead(t.ref("ana"), nobody).reason()).isEqualTo(Reason.NOT_IN_ACL);
        assertThat(access.canRead(t.ref("ana"), quarantined).reason()).isEqualTo(Reason.PERMISSIONS_INCOMPLETE);
        assertThat(access.canRead(t.ref("ana"), deleted).reason()).isEqualTo(Reason.DELETED);
        assertThat(access.canRead(t.ref("ana"), UUID.randomUUID()).reason()).isEqualTo(Reason.NOT_FOUND);
    }

    @Test
    void anotherTenantsDocumentIsDeniedAndAudited() {
        var a = fixtures().tenant("da");
        a.user("ana");
        a.sync();
        var b = fixtures().tenant("db");
        b.user("ana");
        b.sync();
        UUID theirs = b.doc("theirs", b.all());
        assertThat(access.canRead(a.ref("ana"), theirs).reason()).isEqualTo(Reason.TENANT_MISMATCH);
        assertThat(audit.recent(a.id, "access.cross_tenant_denied", 5)).singleElement()
                .satisfies(e -> assertThat(e.subjectId()).isEqualTo(theirs.toString()));
    }

    @Test
    void aRowNamingAnotherTenantsPrincipalsIsInvisibleToBothTenants() {
        var a = fixtures().tenant("da");
        a.group("eng").member("eng", "ana").sync();
        var b = fixtures().tenant("db");
        b.user("bo");
        b.sync();
        // no write path allows this (principals are checked against the tenant); simulate a bad row
        UUID planted = jdbc.sql("""
                INSERT INTO document (tenant_id, source, external_id, source_version, acl, object_key, content_hash,
                    title, acl_observed_at)
                VALUES (?, 'test', 'planted', 1, ?::jsonb, 'k', 'h', 'Planted', now()) RETURNING id""")
                .params(b.id, "[\"" + a.all() + "\", \"" + a.g("eng") + "\"]").query(UUID.class).single();
        assertThat(visible(a.ref("ana"))).doesNotContain(planted);
        assertThat(access.canRead(a.ref("ana"), planted).reason()).isEqualTo(Reason.TENANT_MISMATCH);
        assertThat(visible(b.ref("bo"))).doesNotContain(planted);
        assertThat(access.canRead(b.ref("bo"), planted).allowed()).isFalse();
    }

    @Test
    void suspendingATenantDeniesEveryoneEvenWithCachedPrincipals() {
        var t = fixtures().tenant("da");
        t.user("ana");
        t.sync();
        UUID doc = t.doc("d", t.all());
        assertThat(canRead(t.ref("ana"), doc)).isTrue();   // cached now
        tenants.setStatus(t.slug, "suspended");
        assertThat(access.canRead(t.ref("ana"), doc).reason()).isEqualTo(Reason.TENANT_SUSPENDED);
        assertThat(visible(t.ref("ana"))).isEmpty();
        tenants.setStatus(t.slug, "active");
        assertThat(canRead(t.ref("ana"), doc)).isTrue();
    }

    @Test
    void aNarrowerAclAppliesEvenWhenReadBeforeTheStoredOneButAWiderOneDoesnt() {
        var t = fixtures().tenant("da");
        t.group("eng").member("eng", "ana").member("eng", "bo").sync();
        Instant now = Instant.now();
        write(t, new Acl(List.of(t.u("ana"), t.u("bo"))), now);
        UUID doc = t.docs.get("n");
        // a sync that started earlier read the revocation of bo: applied anyway
        assertThat(write(t, new Acl(List.of(t.u("ana"))), now.minusSeconds(60))).isEqualTo(WriteOutcome.PERMISSIONS_UPDATED);
        assertThat(canRead(t.ref("bo"), doc)).isFalse();
        // an earlier read that would widen access is ignored
        assertThat(write(t, new Acl(List.of(t.g("eng"))), now.minusSeconds(30))).isEqualTo(WriteOutcome.STALE);
        assertThat(canRead(t.ref("bo"), doc)).isFalse();
    }

    WriteOutcome write(PermissionFixtures.TestTenant t, Acl acl, Instant observed) {
        var outcome = documents.upsert(new DocumentWrite(t.id, t.slug, null, "test", "n", 7, "Doc n", null, "doc",
                Instant.now(), Map.of(), acl, "x".getBytes(StandardCharsets.UTF_8), null, true, null, observed));
        t.docs.put("n", jdbc.sql("SELECT id FROM document WHERE tenant_id = ? AND external_id = 'n'").param(t.id)
                .query(UUID.class).single());
        return outcome;
    }

    @Test
    void titleFilterIsLiteralAndStillPermissionFiltered() {
        var t = fixtures().tenant("da");
        t.user("ana");
        t.sync();
        t.doc("plan", t.all());
        t.doc("100%", t.all());
        t.doc("a_b", t.all());
        t.doc("secret plan", t.g("nobody-here"));
        assertThat(access.visibleDocuments(t.ref("ana"), "plan")).extracting(d -> d.title()).containsExactly("Doc plan");
        assertThat(access.visibleDocuments(t.ref("ana"), "100%")).extracting(d -> d.title()).containsExactly("Doc 100%");
        assertThat(access.visibleDocuments(t.ref("ana"), "_")).extracting(d -> d.title()).containsExactly("Doc a_b");
        assertThat(access.visibleDocuments(t.ref("ana"), null, 2)).hasSize(2);
    }

    @Test
    void aclChangesAndDeletionsApplyToTheNextCheckWithoutAnyCache() {
        var t = fixtures().tenant("da");
        t.group("eng").member("eng", "ana").sync();
        UUID doc = t.doc("d", t.g("eng"));
        assertThat(canRead(t.ref("ana"), doc)).isTrue();
        t.doc("d", t.u("someone-else"));                 // newer version, narrower ACL
        assertThat(canRead(t.ref("ana"), doc)).isFalse();
        assertThat(visible(t.ref("ana"))).doesNotContain(doc);
        t.doc("d", t.all());
        assertThat(canRead(t.ref("ana"), doc)).isTrue();
        t.delete("d");
        assertThat(canRead(t.ref("ana"), doc)).isFalse();
    }

    @Test
    void corruptAclIsDeniedByTheLateCheck() {
        var t = fixtures().tenant("da");
        t.user("ana");
        t.sync();
        UUID doc = t.doc("d", t.all());
        jdbc.sql("UPDATE document SET acl = ?::jsonb WHERE id = ?").params("[\"" + t.all() + "\", \"t:elsewhere:all\"]", doc)
                .update();
        assertThat(access.canRead(t.ref("ana"), doc).reason()).isEqualTo(Reason.INVALID_ACL);
    }

    @Test
    void disabledAndUnknownUsersSeeNothing() {
        var t = fixtures().tenant("da");
        t.user("ana");
        t.sync();
        UUID doc = t.doc("d", t.all());
        assertThat(visible(new UserRef(t.id, UUID.randomUUID()))).isEmpty();
        assertThat(access.canRead(new UserRef(t.id, UUID.randomUUID()), doc).reason()).isEqualTo(Reason.UNKNOWN_USER);
        t.disable("ana");
        assertThat(visible(t.ref("ana"))).isEmpty();
        assertThat(access.canRead(t.ref("ana"), doc).reason()).isEqualTo(Reason.USER_DISABLED);
    }

    // --- late check against the source --------------------------------------------------------

    record Sourced(PermissionFixtures.TestTenant tenant, UUID connectorId, UUID doc, FakeConnectorFactory.Script script) {
    }

    /** A document from the fake connector, readable by ana, with permissions 20 minutes old. */
    Sourced staleDocument() {
        var t = fixtures().tenant("ds");
        t.user("ana");
        t.user("bo");
        t.sync();
        var c = connectors.create(new CreateConnector(t.slug, "fake", "fake", Map.of(), Map.of(), true, null));
        documents.upsert(new DocumentWrite(t.id, t.slug, c.id(), "fake", "f-1", VERSION.incrementAndGet(), "Doc", null,
                "doc", Instant.now(), Map.of(), new Acl(List.of(t.u("ana"))), "x".getBytes(StandardCharsets.UTF_8),
                null, true, null, Instant.now().minus(Duration.ofMinutes(20))));
        UUID doc = jdbc.sql("SELECT id FROM document WHERE tenant_id = ? AND external_id = 'f-1'").param(t.id)
                .query(UUID.class).single();
        return new Sourced(t, c.id(), doc, fake.script(c.id()));
    }

    @Test
    void freshPermissionsDontAskTheSource() {
        var s = staleDocument();
        s.script().permissions = id -> SourcePermissions.gone();
        jdbc.sql("UPDATE sync_cursor SET permissions_synced_at = now() WHERE connector_id = ?").param(s.connectorId()).update();
        assertThat(access.canRead(s.tenant().ref("ana"), s.doc()).reason()).isEqualTo(Reason.GRANTED);
        assertThat(s.script().permissionChecks).hasValue(0);
    }

    @Test
    void stalePermissionsConfirmedByTheSourceAreAllowedAndRefreshed() {
        var s = staleDocument();
        var t = s.tenant();
        s.script().permissions = id -> new SourcePermissions(true, new Acl(List.of(t.u("ana"))), true, null);
        assertThat(access.canRead(t.ref("ana"), s.doc()).reason()).isEqualTo(Reason.GRANTED_AFTER_SOURCE_CHECK);
        assertThat(s.script().permissionChecks).hasValue(1);
        // now fresh: the next check doesn't ask again
        assertThat(access.canRead(t.ref("ana"), s.doc()).reason()).isEqualTo(Reason.GRANTED);
        assertThat(s.script().permissionChecks).hasValue(1);
    }

    @Test
    void revocationAtTheSourceDeniesAndIsStored() {
        var s = staleDocument();
        var t = s.tenant();
        s.script().permissions = id -> new SourcePermissions(true, new Acl(List.of(t.u("bo"))), true, null);
        assertThat(access.canRead(t.ref("ana"), s.doc()).reason()).isEqualTo(Reason.REVOKED_AT_SOURCE);
        assertThat(visible(t.ref("ana"))).doesNotContain(s.doc());
        assertThat(visible(t.ref("bo"))).contains(s.doc());
        assertThat(audit.recent(t.id, "permissions.revoked_at_source", 5)).isNotEmpty();
    }

    @Test
    void aWiderAnswerFromTheSourceDoesntWidenThisCheck() {
        var s = staleDocument();
        var t = s.tenant();
        // the source now shares with everyone; bo wasn't in the stored ACL, so this check still says no
        s.script().permissions = id -> new SourcePermissions(true, Acl.tenantWide(t.slug), true, null);
        assertThat(access.canRead(t.ref("bo"), s.doc()).reason()).isEqualTo(Reason.NOT_IN_ACL);
        assertThat(s.script().permissionChecks).hasValue(0);
    }

    @Test
    void deletedAtTheSourceIsDeniedAndTombstoned() {
        var s = staleDocument();
        s.script().permissions = id -> SourcePermissions.gone();
        assertThat(access.canRead(s.tenant().ref("ana"), s.doc()).reason()).isEqualTo(Reason.DELETED_AT_SOURCE);
        assertThat(access.canRead(s.tenant().ref("ana"), s.doc()).reason()).isEqualTo(Reason.DELETED);
    }

    @Test
    void incompleteAnswerQuarantines() {
        var s = staleDocument();
        s.script().permissions = id -> new SourcePermissions(true, Acl.nobody(), false, "source refused");
        assertThat(access.canRead(s.tenant().ref("ana"), s.doc()).reason()).isEqualTo(Reason.PERMISSIONS_INCOMPLETE);
        assertThat(access.describe(s.tenant().id, s.doc()).orElseThrow().permissionState()).isEqualTo("incomplete");
    }

    @Test
    void slowSourceIsCutOffAtTheTimeoutAndDenied() {
        var s = staleDocument();
        var t = s.tenant();
        s.script().permissions = id -> new SourcePermissions(true, new Acl(List.of(t.u("ana"))), true, null);
        s.script().permissionDelayMillis = 2_000;
        long start = System.nanoTime();
        var decision = access.canRead(t.ref("ana"), s.doc());
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertThat(decision.reason()).isEqualTo(Reason.SOURCE_TIMEOUT);
        assertThat(ms).isLessThan(1_000);
    }

    @Test
    void failingDisabledOrUnsupportedSourcesDeny() {
        var s = staleDocument();
        var t = s.tenant();
        s.script().permissions = id -> {
            throw new IllegalStateException("boom");
        };
        assertThat(access.canRead(t.ref("ana"), s.doc()).reason()).isEqualTo(Reason.SOURCE_UNAVAILABLE);

        s.script().permissions = null;   // connector can't check single documents
        assertThat(access.canRead(t.ref("ana"), s.doc()).reason()).isEqualTo(Reason.STALE_UNVERIFIABLE);

        s.script().permissions = id -> new SourcePermissions(true, new Acl(List.of(t.u("ana"))), true, null);
        connectors.update(s.connectorId(), new UpdateConnector(null, null, false, null, null, false, false));
        assertThat(access.canRead(t.ref("ana"), s.doc()).reason()).isEqualTo(Reason.SOURCE_UNAVAILABLE);
    }

    @Test
    void permissionsConfirmedByASuccessfulSyncCountAsFresh() {
        var s = staleDocument();
        connectors.syncNow(s.connectorId());   // fake type doesn't track permissions incrementally
        assertThat(access.describe(s.tenant().id, s.doc()).orElseThrow().connectorPermissionsSyncedAt()).isNull();
        connectors.syncNow(s.connectorId(), true);  // a reconcile does
        assertThat(access.describe(s.tenant().id, s.doc()).orElseThrow().connectorPermissionsSyncedAt()).isNotNull();
        assertThat(access.canRead(s.tenant().ref("ana"), s.doc()).reason()).isEqualTo(Reason.GRANTED);
    }
}
