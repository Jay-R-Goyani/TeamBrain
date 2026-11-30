package com.teambrain.connectors;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport.EventLog;
import com.teambrain.documents.DocumentChanged.ChangeType;
import com.teambrain.documents.internal.ObjectStore;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The Kayzen connector against a small dataset in the generator's file format. */
@IntegrationTest
@Import(ConnectorTestSupport.class)
class KayzenConnectorTests {

    @Autowired
    ConnectorService connectors;

    @Autowired
    Tenants tenants;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ObjectStore objects;

    @Autowired
    EventLog events;

    @TempDir
    Path dir;

    Tenant tenant;
    ConnectorView connector;
    List<String> docs;

    static String row(String id, int version, String title, String body, String acl, boolean deleted) {
        return """
                {"id":"%s","kind":"policy","title":"%s","body":"%s","author":"priya@kayzen.tech",\
                "created_at":"2025-01-01T00:00:00Z","updated_at":"2025-06-01T00:00:00Z","version":%d,\
                "deleted":%s,"acl":%s,"url":"https://intranet.kayzen.tech/documents/%s","metadata":{"team":"hr"}}"""
                .formatted(id, title, body, version, deleted, acl, id);
    }

    void write() throws IOException {
        Files.writeString(dir.resolve("objects/documents.jsonl"), String.join("\n", docs) + "\n");
    }

    @BeforeEach
    void setUp() throws IOException {
        tenant = ConnectorTestSupport.newTenant(tenants);
        Files.createDirectories(dir.resolve("objects"));
        docs = new ArrayList<>(List.of(
                row("doc-1", 1, "Leave policy", "Twenty days.", "{\"company\":true}", false),
                row("doc-2", 1, "Salary bands", "Confidential.", "{\"groups\":[\"hr\"]}", false),
                row("doc-3", 1, "1:1 notes", "Private.", "{\"users\":[\"priya@kayzen.tech\",\"Arjun@kayzen.tech\"]}", false),
                row("doc-4", 2, "Old page", "", "{\"company\":true}", true)));
        write();
        Files.writeString(dir.resolve("objects/tickets.jsonl"),
                row("tkt-1", 1, "Refund stuck", "Help.", "{\"groups\":[\"support\",\"eng\"]}", false)
                        .replace("\"policy\"", "\"ticket\"") + "\n");
        Files.writeString(dir.resolve("objects/chats.jsonl"), "");
        connector = connectors.create(new CreateConnector(tenant.slug(), "kayzen", "Kayzen Technology",
                Map.of("path", dir.toString(), "pageSize", 2), Map.of(), true, null));
    }

    String acl(String id) {
        return jdbc.sql("SELECT acl::text FROM document WHERE tenant_id = ? AND external_id = ?")
                .params(tenant.id(), id).query(String.class).single();
    }

    String content(String id) {
        String key = jdbc.sql("SELECT object_key FROM document WHERE tenant_id = ? AND external_id = ?")
                .params(tenant.id(), id).query(String.class).single();
        return new String(objects.get(key), StandardCharsets.UTF_8);
    }

    long live() {
        return jdbc.sql("SELECT count(*) FROM document WHERE tenant_id = ? AND deleted_at IS NULL")
                .param(tenant.id()).query(Long.class).single();
    }

    @Test
    void firstSyncIngestsEverythingWithAclsAndContent() {
        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().pages()).isEqualTo(3); // 5 objects, 2 per page
        assertThat(result.stats().created()).isEqualTo(4);
        assertThat(live()).isEqualTo(4);
        String t = tenant.slug();
        assertThat(acl("doc-1")).isEqualTo("[\"t:" + t + ":all\"]");
        assertThat(acl("doc-2")).isEqualTo("[\"g:" + t + ":hr\"]");
        assertThat(acl("doc-3")).isEqualTo("[\"u:" + t + ":arjun@kayzen.tech\", \"u:" + t + ":priya@kayzen.tech\"]");
        assertThat(acl("tkt-1")).isEqualTo("[\"g:" + t + ":eng\", \"g:" + t + ":support\"]");
        assertThat(content("doc-1")).isEqualTo("# Leave policy\n\nTwenty days.");
        // deleted at the source before we ever saw it: remembered as a tombstone, not live
        assertThat(jdbc.sql("SELECT deleted_at IS NOT NULL FROM document WHERE tenant_id = ? AND external_id = 'doc-4'")
                .param(tenant.id()).query(Boolean.class).single()).isTrue();
        var meta = jdbc.sql("SELECT metadata->>'collection' FROM document WHERE tenant_id = ? AND external_id = 'tkt-1'")
                .param(tenant.id()).query(String.class).single();
        assertThat(meta).isEqualTo("tickets");
    }

    @Test
    void secondSyncIsANoOp() {
        connectors.syncNow(connector.id());
        int eventsBefore = events.forTenant(tenant.id()).size();

        var second = connectors.syncNow(connector.id());

        assertThat(second.stats().pages()).isEqualTo(1);
        assertThat(second.stats().changed()).isZero();
        assertThat(second.stats().unchanged() + second.stats().stale()).isZero(); // didn't even re-read
        assertThat(events.forTenant(tenant.id())).hasSize(eventsBefore);
    }

    @Test
    void changesInTheSourceAreApplied() throws IOException {
        connectors.syncNow(connector.id());
        docs.set(0, row("doc-1", 2, "Leave policy", "Twenty-two days.", "{\"company\":true}", false));
        docs.set(1, row("doc-2", 2, "Salary bands", "Confidential.", "{\"groups\":[\"hr\",\"finance\"]}", false));
        docs.set(2, row("doc-3", 2, "1:1 notes", "", "{\"users\":[]}", true));
        write();

        var result = connectors.syncNow(connector.id());

        assertThat(result.stats().updated()).isEqualTo(2);
        assertThat(result.stats().deleted()).isEqualTo(1);
        assertThat(content("doc-1")).contains("Twenty-two days.");
        assertThat(acl("doc-2")).contains("g:" + tenant.slug() + ":finance");
        assertThat(live()).isEqualTo(3);
        assertThat(events.forTenant(tenant.id())).filteredOn(e -> e.change() != ChangeType.CREATED)
                .extracting(e -> e.externalId() + ":" + e.change())
                .containsExactlyInAnyOrder("doc-1:UPDATED", "doc-2:UPDATED", "doc-3:DELETED");
    }

    @Test
    void olderVersionInTheSourceDoesNotOverwrite() throws IOException {
        docs.set(0, row("doc-1", 5, "Leave policy", "v5", "{\"company\":true}", false));
        write();
        connectors.syncNow(connector.id());
        docs.set(0, row("doc-1", 4, "Leave policy", "v4 restored from backup", "{\"company\":true}", false));
        write();

        var result = connectors.syncNow(connector.id());

        // every object is re-read because the file changed; all are same-or-older versions
        assertThat(result.stats().stale()).isEqualTo(5);
        assertThat(result.stats().changed()).isZero();
        assertThat(content("doc-1")).contains("v5");
    }

    @Test
    void resumesFromTheSavedCursorMidPass() throws IOException {
        connectors.syncNow(connector.id());
        docs.set(3, row("doc-4", 3, "Old page", "Back again.", "{\"company\":true}", false));
        write();
        // pretend the previous pass over the *new* files stopped after 2 objects
        String fingerprint = jdbc.sql("SELECT cursor::json->>'fingerprint' FROM sync_cursor WHERE connector_id = ?")
                .param(connector.id()).query(String.class).single();
        var first = connectors.syncNow(connector.id()); // walks the changed files once to learn the new fingerprint
        assertThat(first.stats().updated()).isEqualTo(1);
        String newFingerprint = jdbc.sql("SELECT cursor::json->>'fingerprint' FROM sync_cursor WHERE connector_id = ?")
                .param(connector.id()).query(String.class).single();
        assertThat(newFingerprint).isNotEqualTo(fingerprint);
        jdbc.sql("UPDATE sync_cursor SET cursor = ? WHERE connector_id = ?")
                .params("{\"fingerprint\":\"" + newFingerprint + "\",\"offset\":4,\"complete\":false}", connector.id())
                .update();

        var resumed = connectors.syncNow(connector.id());

        // only the 5th object (tkt-1) was read
        assertThat(resumed.stats().pages()).isEqualTo(1);
        assertThat(resumed.stats().unchanged() + resumed.stats().stale()).isEqualTo(1);
    }

    @Test
    void missingDatasetFailsClearly() throws IOException {
        Files.delete(dir.resolve("objects/tickets.jsonl"));
        var result = connectors.syncNow(connector.id());
        assertThat(result.status()).isEqualTo(SyncResult.Status.FAILED);
        assertThat(result.error()).contains("Kayzen dataset not found").contains("make kayzen-generate");
    }

    @Test
    void disconnectingAndReconnectingWithUnchangedDataBringsTheDocumentsBack() {
        connectors.syncNow(connector.id());
        assertThat(live()).isEqualTo(4);

        assertThat(connectors.delete(connector.id())).isEqualTo(4);
        assertThat(live()).isZero();

        connector = connectors.create(new CreateConnector(tenant.slug(), "kayzen", "Kayzen Technology",
                Map.of("path", dir.toString(), "pageSize", 2), Map.of(), true, null));
        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().updated()).isEqualTo(4);
        assertThat(live()).isEqualTo(4);
        assertThat(content("doc-1")).isEqualTo("# Leave policy\n\nTwenty days.");
        assertThat(acl("doc-2")).isEqualTo("[\"g:" + tenant.slug() + ":hr\"]");
        // deleted at the source (with a version): still deleted
        assertThat(jdbc.sql("SELECT deleted_at IS NOT NULL FROM document WHERE tenant_id = ? AND external_id = 'doc-4'")
                .param(tenant.id()).query(Boolean.class).single()).isTrue();
        assertThat(events.forTenant(tenant.id())).filteredOn(e -> e.change() == ChangeType.UPDATED).hasSize(4);
    }

    @Test
    void aMalformedLineIsSkippedAndTheRestIsSynced() throws IOException {
        // a date that doesn't parse, a row without a title, and a line that isn't JSON at all
        docs.set(0, row("doc-1", 1, "Leave policy", "Twenty days.", "{\"company\":true}", false)
                .replace("2025-06-01T00:00:00Z", "last tuesday"));
        docs.set(1, row("doc-2", 1, "Salary bands", "Confidential.", "{\"groups\":[\"hr\"]}", false)
                .replace("\"title\":\"Salary bands\",", ""));
        docs.add(2, "{\"id\":\"doc-9\", truncated");
        write();

        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().rejected()).isEqualTo(3);
        assertThat(result.stats().created()).isEqualTo(2); // doc-3 and tkt-1
        assertThat(live()).isEqualTo(2);
        assertThat(acl("doc-3")).contains("priya@kayzen.tech");
        // the run couldn't vouch for every document's permissions
        assertThat(connectors.get(connector.id()).sync().permissionsSyncedAt()).isNull();
    }
}
