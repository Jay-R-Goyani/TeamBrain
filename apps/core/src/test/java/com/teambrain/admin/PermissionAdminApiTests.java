package com.teambrain.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.AdminTokens;
import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.DocumentWrite;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.IdentitySnapshot;
import com.teambrain.identity.Tenant;
import com.teambrain.permissions.Acl;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/** Permission debugging endpoints: admin only, tenant-scoped, never document content. */
@IntegrationTest
@AutoConfigureMockMvc
@Import(ConnectorTestSupport.class)
class PermissionAdminApiTests {

    static final String SECRET_CONTENT = "TOP-SECRET-BODY-7781";

    @Autowired
    MockMvcTester mvc;
    @Autowired
    IdentityImport identityImport;
    @Autowired
    Documents documents;
    @Autowired
    JdbcClient jdbc;

    Tenant tenant;
    UUID ana;
    UUID doc;

    @BeforeEach
    void setUp() {
        String slug = "pa-" + UUID.randomUUID().toString().substring(0, 8);
        ana = UUID.randomUUID();
        tenant = identityImport.importSnapshot(slug, slug, new IdentitySnapshot(
                List.of(new IdentitySnapshot.User(ana, "ana@x.test", "Ana", null, Map.of())),
                List.of(new IdentitySnapshot.Group(UUID.randomUUID(), "eng", "Eng", null, null)),
                List.of(IdentitySnapshot.Membership.user("eng", "ana@x.test")))).tenant();
        documents.upsert(new DocumentWrite(tenant.id(), slug, null, "test", "d1", 1, "Roadmap", null, "doc",
                Instant.now(), Map.of(), new Acl(List.of("g:" + slug + ":eng")),
                SECRET_CONTENT.getBytes(StandardCharsets.UTF_8), null));
        doc = jdbc.sql("SELECT id FROM document WHERE tenant_id = ?").param(tenant.id()).query(UUID.class).single();
    }

    List<String> paths() {
        String q = "?tenant=" + tenant.slug();
        return List.of("/api/v1/admin/permissions/users/" + ana + q,
                "/api/v1/admin/permissions/users/" + ana + "/documents" + q,
                "/api/v1/admin/permissions/users/" + ana + "/documents/" + doc + q,
                "/api/v1/admin/permissions/documents/" + doc + q,
                "/api/v1/admin/permissions/groups/eng/members" + q,
                "/api/v1/admin/permissions/status" + q,
                "/api/v1/admin/audit" + q);
    }

    @Test
    void everyEndpointNeedsTheAdminRole() {
        for (String path : paths()) {
            assertThat(mvc.get().uri(path).exchange()).as(path).hasStatus(HttpStatus.UNAUTHORIZED);
            assertThat(mvc.get().uri(path).with(AdminTokens.user()).exchange()).as(path).hasStatus(HttpStatus.FORBIDDEN);
        }
        assertThat(mvc.put().uri("/api/v1/admin/users/" + ana + "/status?tenant=" + tenant.slug())
                .with(AdminTokens.user()).contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"disabled\"}")
                .exchange()).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.post().uri("/api/v1/admin/permissions/documents/" + doc + "/refresh?tenant=" + tenant.slug())
                .exchange()).hasStatus(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void adminSeesPrincipalsDecisionsAndAclMetadataButNeverContent() {
        for (String path : paths()) {
            var result = mvc.get().uri(path).with(AdminTokens.admin()).exchange();
            assertThat(result).as(path).hasStatus(HttpStatus.OK);
            assertThat(result).body().asString().doesNotContain(SECRET_CONTENT);
        }
        assertThat(mvc.get().uri(paths().get(0)).with(AdminTokens.admin()).exchange()).bodyJson()
                .isLenientlyEqualTo("{\"status\":\"ACTIVE\",\"groups\":[\"g:%s:eng\"]}".formatted(tenant.slug()));
        assertThat(mvc.get().uri(paths().get(2)).with(AdminTokens.admin()).exchange()).bodyJson()
                .isLenientlyEqualTo("{\"allowed\":true,\"reason\":\"GRANTED\"}");
        assertThat(mvc.get().uri(paths().get(4)).with(AdminTokens.admin()).exchange()).bodyJson()
                .isLenientlyEqualTo("[\"" + ana + "\"]");
    }

    @Test
    void lookupsStayInTheNamedTenant() {
        String other = "po-" + UUID.randomUUID().toString().substring(0, 8);
        identityImport.importSnapshot(other, other, new IdentitySnapshot(List.of(), List.of(), List.of()));
        assertThat(mvc.get().uri("/api/v1/admin/permissions/users/" + ana + "?tenant=" + other).with(AdminTokens.admin())
                .exchange()).bodyJson().isLenientlyEqualTo("{\"status\":\"UNKNOWN_USER\",\"principals\":[]}");
        assertThat(mvc.get().uri("/api/v1/admin/permissions/documents/" + doc + "?tenant=" + other)
                .with(AdminTokens.admin()).exchange()).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.get().uri("/api/v1/admin/permissions/users/" + ana + "?tenant=nope").with(AdminTokens.admin())
                .exchange()).hasStatus(HttpStatus.BAD_REQUEST);
    }

    @Test
    void disablingAUserTakesEffectAndIsAudited() {
        var put = mvc.put().uri("/api/v1/admin/users/" + ana + "/status?tenant=" + tenant.slug()).with(AdminTokens.admin())
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"disabled\"}").exchange();
        assertThat(put).hasStatus(HttpStatus.OK);
        assertThat(mvc.get().uri(paths().get(2)).with(AdminTokens.admin()).exchange()).bodyJson()
                .isLenientlyEqualTo("{\"allowed\":false,\"reason\":\"USER_DISABLED\"}");
        assertThat(mvc.get().uri("/api/v1/admin/audit?tenant=" + tenant.slug() + "&action=user.status_changed")
                .with(AdminTokens.admin()).exchange()).bodyJson()
                .isLenientlyEqualTo("[{\"actor\":\"admin:user\",\"subjectId\":\"" + ana + "\"}]");
    }
}
