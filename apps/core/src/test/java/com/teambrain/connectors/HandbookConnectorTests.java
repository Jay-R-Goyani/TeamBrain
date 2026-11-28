package com.teambrain.connectors;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport.EventLog;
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

/** Handbook connector against a small local git repository (no network). */
@IntegrationTest
@Import(ConnectorTestSupport.class)
class HandbookConnectorTests {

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
    Path repo;

    Tenant tenant;
    ConnectorView connector;

    void git(String... args) throws Exception {
        var cmd = new ArrayList<>(List.of("git", "-C", repo.toString(), "-c", "user.name=Test",
                "-c", "user.email=test@example.test", "-c", "commit.gpgsign=false"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
    }

    void file(String path, String content) throws IOException {
        Path f = repo.resolve(path);
        Files.createDirectories(f.getParent());
        Files.writeString(f, content);
    }

    void commit(String message) throws Exception {
        git("add", "-A");
        git("commit", "-q", "-m", message);
    }

    @BeforeEach
    void setUp() throws Exception {
        tenant = ConnectorTestSupport.newTenant(tenants);
        git("init", "-q", "-b", "main");
        file("content/handbook/_index.md", "---\ntitle: The Handbook\n---\nWelcome.\n");
        file("content/handbook/values/_index.md", "---\ntitle: \"Values\"\ndescription: What we value\n---\n## CREDIT\n");
        file("content/handbook/engineering/on-call.md", "# On-call guide\n\nPage the SRE.\n");
        file("content/handbook/engineering/diagram.png", "not markdown");
        file("content/handbook/engineering/binary.md", "has a \0 byte");
        file("README.md", "# Repo readme, outside the content dir\n");
        commit("initial");
        connector = connectors.create(new CreateConnector(tenant.slug(), "gitlab-handbook", "GitLab Handbook",
                Map.of("repoPath", repo.toString(), "pageSize", 2), Map.of(), true, null));
    }

    List<String> liveIds() {
        return jdbc.sql("SELECT external_id FROM document WHERE tenant_id = ? AND deleted_at IS NULL ORDER BY 1")
                .param(tenant.id()).query(String.class).list();
    }

    Map<String, Object> row(String id) {
        return jdbc.sql("SELECT title, url, acl::text AS acl, metadata->>'description' AS description, object_key "
                + "FROM document WHERE tenant_id = ? AND external_id = ?").params(tenant.id(), id)
                .query().singleRow();
    }

    @Test
    void firstSyncReadsMarkdownUnderTheContentDirOnly() {
        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(liveIds()).containsExactlyInAnyOrder("content/handbook/_index.md",
                "content/handbook/engineering/on-call.md", "content/handbook/values/_index.md");
        var values = row("content/handbook/values/_index.md");
        assertThat(values.get("title")).isEqualTo("Values");
        assertThat(values.get("description")).isEqualTo("What we value");
        assertThat(values.get("url")).isEqualTo("https://handbook.gitlab.com/handbook/values/");
        assertThat(values.get("acl")).isEqualTo("[\"t:" + tenant.slug() + ":all\"]");
        var onCall = row("content/handbook/engineering/on-call.md");
        assertThat(onCall.get("title")).isEqualTo("On-call guide");
        assertThat(onCall.get("url")).isEqualTo("https://handbook.gitlab.com/handbook/engineering/on-call/");
        assertThat(new String(objects.get((String) onCall.get("object_key")), StandardCharsets.UTF_8))
                .isEqualTo("# On-call guide\n\nPage the SRE.\n");
    }

    @Test
    void secondSyncWithoutNewCommitsIsANoOp() {
        connectors.syncNow(connector.id());
        int before = events.forTenant(tenant.id()).size();

        var second = connectors.syncNow(connector.id());

        assertThat(second.stats().pages()).isEqualTo(1);
        assertThat(second.stats().changed() + second.stats().unchanged() + second.stats().stale()).isZero();
        assertThat(events.forTenant(tenant.id())).hasSize(before);
    }

    @Test
    void changedAddedAndDeletedFilesAreApplied() throws Exception {
        connectors.syncNow(connector.id());
        String oldKey = (String) row("content/handbook/engineering/on-call.md").get("object_key");
        file("content/handbook/engineering/on-call.md", "# On-call guide\n\nPage the SRE, then the EM.\n");
        file("content/handbook/security/_index.md", "---\ntitle: Security\n---\n");
        Files.delete(repo.resolve("content/handbook/values/_index.md"));
        commit("edit, add, delete");

        var result = connectors.syncNow(connector.id());

        assertThat(result.stats().created()).isEqualTo(1);
        assertThat(result.stats().updated()).isEqualTo(1);
        assertThat(result.stats().deleted()).isEqualTo(1);
        assertThat(result.stats().unchanged()).isZero(); // only changed files were looked at
        assertThat(liveIds()).containsExactlyInAnyOrder("content/handbook/_index.md",
                "content/handbook/engineering/on-call.md", "content/handbook/security/_index.md");
        String newKey = (String) row("content/handbook/engineering/on-call.md").get("object_key");
        assertThat(newKey).isNotEqualTo(oldKey);
        assertThat(new String(objects.get(newKey), StandardCharsets.UTF_8)).contains("then the EM");
    }

    @Test
    void renamedFileMovesToANewId() throws Exception {
        connectors.syncNow(connector.id());
        git("mv", "content/handbook/engineering/on-call.md", "content/handbook/engineering/on-call-guide.md");
        commit("rename");

        var result = connectors.syncNow(connector.id());

        assertThat(result.stats().created()).isEqualTo(1);
        assertThat(result.stats().deleted()).isEqualTo(1);
        assertThat(liveIds()).contains("content/handbook/engineering/on-call-guide.md")
                .doesNotContain("content/handbook/engineering/on-call.md");
    }

    @Test
    void lostCursorFallsBackToAFullScanWithoutDuplicates() throws Exception {
        connectors.syncNow(connector.id());
        jdbc.sql("UPDATE sync_cursor SET cursor = NULL WHERE connector_id = ?").param(connector.id()).update();

        var result = connectors.syncNow(connector.id());

        assertThat(result.status()).isEqualTo(SyncResult.Status.SUCCEEDED);
        assertThat(result.stats().changed()).isZero();
        assertThat(result.stats().unchanged()).isEqualTo(3);
        assertThat(liveIds()).hasSize(3);
    }

    @Test
    void cursorRecordsTheSyncedCommit() throws Exception {
        connectors.syncNow(connector.id());
        String cursor = jdbc.sql("SELECT cursor FROM sync_cursor WHERE connector_id = ?").param(connector.id())
                .query(String.class).single();
        var head = new ProcessBuilder("git", "-C", repo.toString(), "rev-parse", "HEAD").start();
        String sha = new String(head.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertThat(cursor).contains("\"commit\":\"" + sha + "\"").contains("\"target\":null");
    }

    @Test
    void missingRepositoryFailsClearly() throws IOException {
        var other = connectors.create(new CreateConnector(ConnectorTestSupport.newTenant(tenants).slug(),
                "gitlab-handbook", "missing", Map.of("repoPath", repo.resolve("nope").toString()), Map.of(), true,
                null));
        var result = connectors.syncNow(other.id());
        assertThat(result.status()).isEqualTo(SyncResult.Status.FAILED);
        assertThat(result.error()).contains("handbook repository not found").contains("make handbook-clone");
    }
}
