package com.teambrain.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.connectors.ConnectorTestSupport.EventLog;
import com.teambrain.documents.DocumentChanged.ChangeType;
import com.teambrain.documents.internal.ObjectStore;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.permissions.Acl;
import com.teambrain.permissions.Principal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
@Import(ConnectorTestSupport.class)
class DocumentsVersionGuardTests {

    @Autowired
    Documents documents;

    @Autowired
    Tenants tenants;

    @Autowired
    ObjectStore objects;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventLog events;

    Tenant tenant;

    @BeforeEach
    void setUp() {
        tenant = ConnectorTestSupport.newTenant(tenants);
    }

    DocumentWrite write(String id, long version, String text, Acl acl) {
        return new DocumentWrite(tenant.id(), tenant.slug(), null, "test", id, version, "T", "https://x/" + id,
                "page", null, Map.of("a", 1), acl, text.getBytes(StandardCharsets.UTF_8), "text/plain");
    }

    DocumentWrite write(String id, long version, String text) {
        return write(id, version, text, Acl.tenantWide(tenant.slug()));
    }

    String storedText(String id) {
        String key = jdbc.sql("SELECT object_key FROM document WHERE tenant_id = ? AND external_id = ?")
                .params(tenant.id(), id).query(String.class).single();
        return new String(objects.get(key), StandardCharsets.UTF_8);
    }

    long storedVersion(String id) {
        return jdbc.sql("SELECT source_version FROM document WHERE tenant_id = ? AND external_id = ?")
                .params(tenant.id(), id).query(Long.class).single();
    }

    List<ChangeType> changes() {
        return events.forTenant(tenant.id()).stream().map(DocumentChanged::change).toList();
    }

    @Test
    void createStoresRowContentAndPublishesCreated() {
        assertThat(documents.upsert(write("a", 1, "hello"))).isEqualTo(WriteOutcome.CREATED);

        assertThat(storedText("a")).isEqualTo("hello");
        String key = Documents.objectKey(tenant.id(), "test", "a", 1);
        assertThat(key).startsWith(tenant.id() + "/test/a/1");
        assertThat(objects.metadata(key)).containsKey("sha256");
        var acl = jdbc.sql("SELECT acl::text FROM document WHERE tenant_id = ? AND external_id = 'a'")
                .param(tenant.id()).query(String.class).single();
        assertThat(acl).isEqualTo("[\"t:" + tenant.slug() + ":all\"]");
        assertThat(changes()).containsExactly(ChangeType.CREATED);
    }

    @Test
    void sameOrOlderVersionIsIgnored() {
        documents.upsert(write("a", 5, "v5"));
        assertThat(documents.upsert(write("a", 5, "different text"))).isEqualTo(WriteOutcome.STALE);
        assertThat(documents.upsert(write("a", 3, "older"))).isEqualTo(WriteOutcome.STALE);
        assertThat(storedText("a")).isEqualTo("v5");
        assertThat(storedVersion("a")).isEqualTo(5);
        assertThat(changes()).containsExactly(ChangeType.CREATED);
    }

    @Test
    void olderVersionArrivingAfterNewerCannotOverwrite() {
        documents.upsert(write("a", 1, "v1"));
        documents.upsert(write("a", 3, "v3"));
        assertThat(documents.upsert(write("a", 2, "v2 arrived late"))).isEqualTo(WriteOutcome.STALE);
        assertThat(storedText("a")).isEqualTo("v3");
        assertThat(storedVersion("a")).isEqualTo(3);
    }

    @Test
    void newerVersionWithSameContentBumpsVersionWithoutEvent() {
        documents.upsert(write("a", 1, "same"));
        assertThat(documents.upsert(write("a", 2, "same"))).isEqualTo(WriteOutcome.UNCHANGED);
        assertThat(storedVersion("a")).isEqualTo(2);
        // the bump matters: a version-1.5-style straggler must still be rejected
        assertThat(documents.upsert(write("a", 2, "other"))).isEqualTo(WriteOutcome.STALE);
        assertThat(changes()).containsExactly(ChangeType.CREATED);
    }

    @Test
    void newerVersionWithNewContentUpdatesAndKeepsOldObject() {
        documents.upsert(write("a", 1, "v1"));
        assertThat(documents.upsert(write("a", 2, "v2"))).isEqualTo(WriteOutcome.UPDATED);
        assertThat(storedText("a")).isEqualTo("v2");
        assertThat(new String(objects.get(Documents.objectKey(tenant.id(), "test", "a", 1)), StandardCharsets.UTF_8))
                .isEqualTo("v1");
        assertThat(changes()).containsExactly(ChangeType.CREATED, ChangeType.UPDATED);
    }

    @Test
    void aclOnlyChangeIsAnUpdate() {
        documents.upsert(write("a", 1, "x"));
        var hrOnly = Acl.of(List.of(Principal.group(tenant.slug(), "hr")));
        assertThat(documents.upsert(write("a", 2, "x", hrOnly))).isEqualTo(WriteOutcome.UPDATED);
        var acl = jdbc.sql("SELECT acl::text FROM document WHERE tenant_id = ? AND external_id = 'a'")
                .param(tenant.id()).query(String.class).single();
        assertThat(acl).isEqualTo("[\"g:" + tenant.slug() + ":hr\"]");
    }

    @Test
    void deleteThenStaleRecreateThenNewerRestore() {
        documents.upsert(write("a", 1, "v1"));
        var deletion = new DocumentDeletion(tenant.id(), null, "test", "a", 2);
        assertThat(documents.delete(deletion)).isEqualTo(WriteOutcome.DELETED);
        assertThat(documents.delete(deletion)).isEqualTo(WriteOutcome.STALE);
        assertThat(documents.delete(new DocumentDeletion(tenant.id(), null, "test", "a", 3)))
                .isEqualTo(WriteOutcome.UNCHANGED);

        assertThat(documents.upsert(write("a", 1, "v1 replayed"))).isEqualTo(WriteOutcome.STALE);
        assertThat(documents.upsert(write("a", 4, "back"))).isEqualTo(WriteOutcome.UPDATED);
        assertThat(storedText("a")).isEqualTo("back");
        boolean deleted = jdbc.sql("SELECT deleted_at IS NOT NULL FROM document WHERE tenant_id = ? AND external_id = 'a'")
                .param(tenant.id()).query(Boolean.class).single();
        assertThat(deleted).isFalse();
        assertThat(changes()).containsExactly(ChangeType.CREATED, ChangeType.DELETED, ChangeType.UPDATED);
    }

    boolean deleted(String id) {
        return jdbc.sql("SELECT deleted_at IS NOT NULL FROM document WHERE tenant_id = ? AND external_id = ?")
                .params(tenant.id(), id).query(Boolean.class).single();
    }

    DocumentDeletion unversioned(String id) {
        return new DocumentDeletion(tenant.id(), null, "test", id, DocumentDeletion.UNKNOWN_VERSION);
    }

    @Test
    void deletionWithoutVersionKeepsTheVersionAndTheSameVersionRevives() {
        documents.upsert(write("a", 3, "v3"));
        // a sweep, a connector removal or the late check: the source didn't say at which version
        assertThat(documents.delete(unversioned("a"))).isEqualTo(WriteOutcome.DELETED);
        assertThat(storedVersion("a")).isEqualTo(3);
        assertThat(deleted("a")).isTrue();
        assertThat(documents.delete(unversioned("a"))).isEqualTo(WriteOutcome.UNCHANGED);
        assertThat(documents.upsert(write("a", 2, "older"))).isEqualTo(WriteOutcome.STALE);
        assertThat(deleted("a")).isTrue();

        // the source lists the unchanged document again (reconnect, a sweep that was wrong)
        assertThat(documents.upsert(write("a", 3, "v3"))).isEqualTo(WriteOutcome.UPDATED);
        assertThat(deleted("a")).isFalse();
        assertThat(storedText("a")).isEqualTo("v3");
        assertThat(storedVersion("a")).isEqualTo(3);
        // live again: the version guard is back to normal
        assertThat(documents.upsert(write("a", 3, "v3 again"))).isEqualTo(WriteOutcome.STALE);
        assertThat(changes()).containsExactly(ChangeType.CREATED, ChangeType.DELETED, ChangeType.UPDATED);
    }

    @Test
    void deletionWithoutVersionThenNewerVersionRevivesToo() {
        documents.upsert(write("a", 3, "v3"));
        documents.delete(unversioned("a"));
        assertThat(documents.upsert(write("a", 4, "v4"))).isEqualTo(WriteOutcome.UPDATED);
        assertThat(storedText("a")).isEqualTo("v4");
        assertThat(deleted("a")).isFalse();
    }

    @Test
    void versionedDeletionStillRejectsSameAndOlderVersions() {
        documents.upsert(write("a", 3, "v3"));
        assertThat(documents.delete(new DocumentDeletion(tenant.id(), null, "test", "a", 4)))
                .isEqualTo(WriteOutcome.DELETED);
        assertThat(documents.upsert(write("a", 4, "v4"))).isEqualTo(WriteOutcome.STALE);
        assertThat(documents.upsert(write("a", 3, "v3"))).isEqualTo(WriteOutcome.STALE);
        assertThat(deleted("a")).isTrue();
        // a later unversioned deletion (sweep) doesn't weaken it
        assertThat(documents.delete(unversioned("a"))).isEqualTo(WriteOutcome.UNCHANGED);
        assertThat(documents.upsert(write("a", 4, "v4"))).isEqualTo(WriteOutcome.STALE);
        assertThat(documents.upsert(write("a", 5, "v5"))).isEqualTo(WriteOutcome.UPDATED);
        assertThat(deleted("a")).isFalse();
    }

    @Test
    void versionedDeletionOfAnUnversionedTombstonePinsItsVersion() {
        documents.upsert(write("a", 3, "v3"));
        documents.delete(unversioned("a"));
        // the source now says: deleted at version 3
        assertThat(documents.delete(new DocumentDeletion(tenant.id(), null, "test", "a", 3)))
                .isEqualTo(WriteOutcome.UNCHANGED);
        assertThat(documents.upsert(write("a", 3, "v3"))).isEqualTo(WriteOutcome.STALE);
        assertThat(documents.upsert(write("a", 4, "v4"))).isEqualTo(WriteOutcome.UPDATED);
    }

    @Test
    void deletionWithoutVersionOfAnUnknownDocumentDoesNotBlockIt() {
        assertThat(documents.delete(unversioned("ghost"))).isEqualTo(WriteOutcome.UNCHANGED);
        assertThat(deleted("ghost")).isTrue();
        assertThat(documents.upsert(write("ghost", 1, "exists after all"))).isEqualTo(WriteOutcome.UPDATED);
        assertThat(deleted("ghost")).isFalse();
        assertThat(storedText("ghost")).isEqualTo("exists after all");
    }

    @Test
    void lateCheckDeletionCanBeUndoneByTheSource() {
        documents.upsert(write("a", 2, "v2"));
        UUID id = jdbc.sql("SELECT id FROM document WHERE tenant_id = ? AND external_id = 'a'")
                .param(tenant.id()).query(UUID.class).single();
        assertThat(documents.deleteChecked(tenant.id(), id)).isEqualTo(WriteOutcome.DELETED);
        assertThat(documents.upsert(write("a", 2, "v2"))).isEqualTo(WriteOutcome.UPDATED);
        assertThat(deleted("a")).isFalse();
    }

    @Test
    void deleteOfUnknownDocumentLeavesTombstoneThatBlocksOlderCreate() {
        assertThat(documents.delete(new DocumentDeletion(tenant.id(), null, "test", "ghost", 5)))
                .isEqualTo(WriteOutcome.UNCHANGED);
        assertThat(documents.upsert(write("ghost", 4, "older create"))).isEqualTo(WriteOutcome.STALE);
        assertThat(changes()).isEmpty();
    }

    @Test
    void aclFromAnotherTenantIsRejected() {
        var foreign = Acl.of(List.of(Principal.group("someone-else", "hr")));
        assertThatThrownBy(() -> documents.upsert(write("a", 1, "x", foreign)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not in tenant");
    }

    @Test
    void sameExternalIdInTwoTenantsAreSeparateDocuments() {
        Tenant other = ConnectorTestSupport.newTenant(tenants);
        documents.upsert(write("shared-id", 1, "mine"));
        documents.upsert(new DocumentWrite(other.id(), other.slug(), null, "test", "shared-id", 1, "T", null, null,
                null, null, Acl.tenantWide(other.slug()), "theirs".getBytes(StandardCharsets.UTF_8), null));
        assertThat(storedText("shared-id")).isEqualTo("mine");
    }
}
