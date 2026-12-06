package com.teambrain.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.IntegrationTest;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class SchemaMigrationTests {

    @Autowired
    Flyway flyway;

    @Autowired
    JdbcClient jdbc;

    @Test
    void allMigrationsAppliedInOrder() {
        var applied = flyway.info().applied();
        assertThat(applied).extracting(m -> m.getVersion().getVersion())
                .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "15", "16", "17", "18", "19");
        assertThat(applied).allSatisfy(m -> assertThat(m.getState().isApplied()).isTrue());
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(applied).extracting(MigrationInfo::getDescription)
                .containsExactly("extensions", "identity", "event publication", "connectors", "documents",
                        "document connector same tenant", "source identities permissions runs", "permissions", "indexing search answers", "answer evidence", "embedding rejections", "knowledge graph", "search vocabulary", "agents and incidents", "usage retention indexes",
                        "reliability", "connector source key", "request traces", "sensitive findings");
    }

    @Test
    void expectedTablesExist() {
        var tables = jdbc.sql("SELECT tablename FROM pg_tables WHERE schemaname = 'public'")
                .query(String.class).set();
        assertThat(tables).contains("tenant", "app_user", "user_group", "group_member", "event_publication",
                "connector", "connector_secret", "sync_cursor", "document", "chunk");
    }

    @Test
    void chunkHas768DimensionVectorsWithAnHnswIndexAndNoAclCopy() {
        int dims = jdbc.sql("SELECT atttypmod FROM pg_attribute WHERE attrelid = 'chunk'::regclass AND attname = 'embedding'")
                .query(Integer.class).single();
        assertThat(dims).isEqualTo(768);
        var indexes = jdbc.sql("SELECT indexdef FROM pg_indexes WHERE tablename = 'chunk'").query(String.class).list();
        assertThat(indexes).anySatisfy(d -> assertThat(d).contains("hnsw").contains("vector_cosine_ops"));
        assertThat(indexes).anySatisfy(d -> assertThat(d).contains("gin (search_tsv)"));
        // the ACL is read from the document at query time; a copy could drift
        var columns = jdbc.sql("SELECT column_name FROM information_schema.columns WHERE table_name = 'chunk'")
                .query(String.class).list();
        assertThat(columns).doesNotContain("acl");
    }

    @Test
    void conversationsCantPointAtAnotherTenantsUser() {
        UUID a = tenant();
        UUID b = tenant();
        UUID userB = user(b, "x@b.test");
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO conversation (tenant_id, user_id, title) VALUES (?, ?, 't')")
                .params(a, userB).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void eventPublicationMatchesModulithV2Schema() {
        var columns = jdbc.sql("SELECT column_name FROM information_schema.columns WHERE table_name = 'event_publication'")
                .query(String.class).set();
        assertThat(columns).containsExactlyInAnyOrder("id", "listener_id", "event_type", "serialized_event",
                "publication_date", "completion_date", "status", "completion_attempts", "last_resubmission_date");
    }

    @Test
    void emailIsUniquePerTenantNotGlobally() {
        UUID a = tenant();
        UUID b = tenant();
        user(a, "priya@kayzen.tech");
        user(b, "priya@kayzen.tech");
        assertThatThrownBy(() -> user(a, "priya@kayzen.tech")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void emailMustBeLowerCase() {
        assertThatThrownBy(() -> user(tenant(), "Priya@kayzen.tech")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void membershipCannotCrossTenants() {
        UUID a = tenant();
        UUID b = tenant();
        UUID groupInA = group(a, "eng", null);
        UUID userInB = user(b, "x@b.in");
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO group_member (tenant_id, group_id, member_user_id) VALUES (?, ?, ?)")
                .params(a, groupInA, userInB).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void parentGroupMustBeInSameTenant() {
        UUID a = tenant();
        UUID b = tenant();
        UUID parentInA = group(a, "eng", null);
        assertThatThrownBy(() -> group(b, "eng-payments", parentInA)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void membershipNeedsExactlyOneMember() {
        UUID t = tenant();
        UUID g = group(t, "eng", null);
        UUID sub = group(t, "eng-payments", g);
        UUID u = user(t, "a@kayzen.tech");
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO group_member (tenant_id, group_id) VALUES (?, ?)")
                .params(t, g).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql(
                "INSERT INTO group_member (tenant_id, group_id, member_user_id, member_group_id) VALUES (?, ?, ?, ?)")
                .params(t, g, u, sub).update()).isInstanceOf(DataIntegrityViolationException.class);
        // nested group membership is allowed
        jdbc.sql("INSERT INTO group_member (tenant_id, group_id, member_group_id) VALUES (?, ?, ?)").params(t, g, sub).update();
    }

    @Test
    void connectorConfigRejectsCredentialKeys() {
        UUID t = tenant();
        assertThatThrownBy(() -> jdbc.sql(
                "INSERT INTO connector (tenant_id, source_type, name, config) VALUES (?, 'kayzen', 'c', '{\"token\":\"x\"}'::jsonb)")
                .param(t).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void documentIdentityIsUniquePerTenantSourceExternalId() {
        UUID a = tenant();
        UUID b = tenant();
        document(a, "kayzen", "doc-1");
        document(b, "kayzen", "doc-1");
        document(a, "handbook", "doc-1");
        assertThatThrownBy(() -> document(a, "kayzen", "doc-1")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void documentCannotReferenceAnotherTenantsConnector() {
        UUID a = tenant();
        UUID b = tenant();
        UUID connectorInB = jdbc.sql("INSERT INTO connector (tenant_id, source_type, name) VALUES (?, 'x', 'c') RETURNING id")
                .param(b).query(UUID.class).single();
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO document (tenant_id, connector_id, source, external_id, source_version, acl, object_key,
                    content_hash) VALUES (?, ?, 's', 'x', 1, '[]', 'k', 'h')
                """).params(a, connectorInB).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void deletingAConnectorKeepsItsDocuments() {
        UUID t = tenant();
        UUID c = jdbc.sql("INSERT INTO connector (tenant_id, source_type, name) VALUES (?, 'x', 'c') RETURNING id")
                .param(t).query(UUID.class).single();
        jdbc.sql("""
                INSERT INTO document (tenant_id, connector_id, source, external_id, source_version, acl, object_key,
                    content_hash) VALUES (?, ?, 's', 'x', 1, '[]', 'k', 'h')
                """).params(t, c).update();
        jdbc.sql("DELETE FROM connector WHERE id = ?").param(c).update();
        var row = jdbc.sql("SELECT tenant_id, connector_id FROM document WHERE tenant_id = ?").param(t)
                .query().singleRow();
        assertThat(row.get("connector_id")).isNull();
        assertThat(row.get("tenant_id")).isEqualTo(t);
    }

    @Test
    void quarantinedDocumentMustHaveAnEmptyAcl() {
        UUID t = tenant();
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO document (tenant_id, source, external_id, source_version, acl, object_key, content_hash,
                    permission_state) VALUES (?, 's', 'q', 1, '["t:x:all"]', 'k', 'h', 'incomplete')
                """).param(t).update()).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.sql("""
                INSERT INTO document (tenant_id, source, external_id, source_version, acl, object_key, content_hash,
                    permission_state) VALUES (?, 's', 'q', 1, '[]', 'k', 'h', 'incomplete')
                """).param(t).update();
    }

    @Test
    void oneSourceAccountPerUser() {
        UUID t = tenant();
        UUID u = user(t, "a@kayzen.tech");
        jdbc.sql("INSERT INTO source_identity (tenant_id, source, kind, source_id, user_id) VALUES (?, 'slack', 'user', 'U1', ?)")
                .params(t, u).update();
        assertThatThrownBy(() -> jdbc.sql(
                "INSERT INTO source_identity (tenant_id, source, kind, source_id, user_id) VALUES (?, 'slack', 'user', 'U2', ?)")
                .params(t, u).update()).isInstanceOf(DataIntegrityViolationException.class);
        // a different source is fine
        jdbc.sql("INSERT INTO source_identity (tenant_id, source, kind, source_id, user_id) VALUES (?, 'jira', 'user', 'x', ?)")
                .params(t, u).update();
    }

    @Test
    void identityCannotMapToAnotherTenantsUser() {
        UUID a = tenant();
        UUID b = tenant();
        UUID userInB = user(b, "b@kayzen.tech");
        assertThatThrownBy(() -> jdbc.sql(
                "INSERT INTO source_identity (tenant_id, source, kind, source_id, user_id) VALUES (?, 'slack', 'user', 'U1', ?)")
                .params(a, userInB).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void documentAclMustBeAnArray() {
        UUID t = tenant();
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO document (tenant_id, source, external_id, source_version, acl, object_key, content_hash)
                VALUES (?, 's', 'x', 1, '{"readers":[]}'::jsonb, 'k', 'h')
                """).param(t).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void liveDocumentMustHaveContent() {
        UUID t = tenant();
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO document (tenant_id, source, external_id, source_version, acl) VALUES (?, 's', 'x', 1, '[]')
                """).param(t).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void visibilityQueryCanUseTheAclIndex() {
        var indexes = jdbc.sql("SELECT indexdef FROM pg_indexes WHERE tablename = 'document'").query(String.class).list();
        // ?| needs the default jsonb_ops operator class; jsonb_path_ops would silently force a scan
        assertThat(indexes).anySatisfy(d -> assertThat(d).contains("document_acl_visible_idx").contains("gin (acl)")
                .doesNotContain("jsonb_path_ops"));
        assertThat(indexes).noneSatisfy(d -> assertThat(d).contains("jsonb_path_ops"));
    }

    @Test
    void auditEventsNeedAWellFormedAction() {
        UUID t = tenant();
        jdbc.sql("INSERT INTO audit_event (tenant_id, actor, action) VALUES (?, 'system', 'identity.linked')").param(t).update();
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO audit_event (tenant_id, actor, action) VALUES (?, 'system', 'DROP TABLE')")
                .param(t).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO audit_event (tenant_id, actor, action, details) VALUES (?, 'system', 'x.y', '[]'::jsonb)""")
                .param(t).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    private UUID tenant() {
        String slug = "t-" + UUID.randomUUID().toString().substring(0, 8);
        return jdbc.sql("INSERT INTO tenant (slug, name) VALUES (?, ?) RETURNING id").params(slug, slug)
                .query(UUID.class).single();
    }

    private UUID user(UUID tenant, String email) {
        return jdbc.sql("INSERT INTO app_user (tenant_id, email, display_name) VALUES (?, ?, 'x') RETURNING id")
                .params(tenant, email).query(UUID.class).single();
    }

    private UUID group(UUID tenant, String key, UUID parent) {
        return jdbc.sql("INSERT INTO user_group (tenant_id, group_key, name, parent_group_id) VALUES (?, ?, ?, ?) RETURNING id")
                .params(tenant, key, key, parent).query(UUID.class).single();
    }

    private void document(UUID tenant, String source, String externalId) {
        jdbc.sql("""
                INSERT INTO document (tenant_id, source, external_id, source_version, acl, object_key, content_hash)
                VALUES (?, ?, ?, 1, '[]', 'k', 'h')
                """).params(tenant, source, externalId).update();
    }
}
