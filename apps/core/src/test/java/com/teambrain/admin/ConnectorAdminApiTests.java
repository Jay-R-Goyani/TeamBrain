package com.teambrain.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.AdminTokens;
import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.connectors.FakeConnectorFactory;
import com.teambrain.connectors.spi.SyncCursor;
import com.teambrain.connectors.spi.SyncPage;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@AutoConfigureMockMvc
@Import(ConnectorTestSupport.class)
class ConnectorAdminApiTests {

    static final RequestPostProcessor ADMIN = AdminTokens.admin();

    @Autowired
    MockMvcTester mvc;

    @Autowired
    Tenants tenants;

    @Autowired
    FakeConnectorFactory fake;

    @Autowired
    JsonMapper json;

    @Autowired
    JdbcClient jdbc;

    Tenant tenant;

    @BeforeEach
    void setUp() {
        tenant = ConnectorTestSupport.newTenant(tenants);
    }

    MvcTestResult create(String body) {
        return mvc.post().uri("/api/v1/admin/connectors").with(ADMIN).contentType(MediaType.APPLICATION_JSON)
                .content(body).exchange();
    }

    @Test
    void createReturns201WithoutSecretValues() {
        var result = create("""
                {"tenant": "%s", "type": "fake", "name": "My fake", "config": {"site": "x"},
                 "secrets": {"apiToken": "super-secret-value"}}
                """.formatted(tenant.slug()));

        assertThat(result).hasStatus(HttpStatus.CREATED).hasHeader("Location", result.getResponse()
                .getHeader("Location"));
        assertThat(result.getResponse().getHeader("Location")).startsWith("/api/v1/admin/connectors/");
        assertThat(result).bodyJson().isLenientlyEqualTo("""
                {"tenant": "%s", "type": "fake", "name": "My fake", "config": {"site": "x"}, "enabled": true,
                 "secretNames": ["apiToken"], "sync": {"status": "idle"}}
                """.formatted(tenant.slug()));
        assertThat(result).body().asString().doesNotContain("super-secret-value");
    }

    @Test
    void credentialsInConfigAreRejected() {
        assertThat(create("""
                {"tenant": "%s", "type": "fake", "name": "x", "config": {"apiToken": "oops"}}
                """.formatted(tenant.slug())))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().extractingPath("$.detail").asString().contains("secrets").doesNotContain("oops");
    }

    @Test
    void validationErrors() {
        assertThat(create("{\"tenant\": \"\", \"type\": \"fake\", \"name\": \"x\"}")).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(create("{\"tenant\": \"%s\", \"type\": \"Bad Type\", \"name\": \"x\"}".formatted(tenant.slug())))
                .hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(create("{\"tenant\": \"%s\", \"type\": \"fake\", \"name\": \"x\", \"syncIntervalSeconds\": 5}"
                .formatted(tenant.slug()))).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(create("{\"tenant\": \"no-such-tenant\", \"type\": \"fake\", \"name\": \"x\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST).bodyJson().extractingPath("$.detail").asString()
                .contains("unknown tenant");
        assertThat(create("{\"tenant\": \"%s\", \"type\": \"nope\", \"name\": \"x\"}".formatted(tenant.slug())))
                .hasStatus(HttpStatus.BAD_REQUEST).bodyJson().extractingPath("$.detail").asString()
                .contains("unknown connector type");
        assertThat(create("{\"tenant\": \"%s\", \"type\": \"fake\", \"name\": \"x\", \"config\": {\"invalid\": 1}}"
                .formatted(tenant.slug()))).hasStatus(HttpStatus.BAD_REQUEST);
    }

    @Test
    void aSecondConnectorOfATypeGetsItsOwnSourceButNotTheSameName() {
        String body = "{\"tenant\": \"%s\", \"type\": \"fake\", \"name\": \"one\"}".formatted(tenant.slug());
        assertThat(create(body)).hasStatus(HttpStatus.CREATED);
        assertThat(create(body.replace("one", "two"))).hasStatus(HttpStatus.CREATED);
        assertThat(jdbc.sql("SELECT source_key FROM connector WHERE tenant_id = ? ORDER BY created_at")
                .param(tenant.id()).query(String.class).list()).containsExactly("fake", "fake.two");
        assertThat(create(body)).hasStatus(HttpStatus.CONFLICT);
    }

    @Test
    void syncRunsInBackgroundAndStatusCanBePolled() {
        var created = create("{\"tenant\": \"%s\", \"type\": \"fake\", \"name\": \"s\"}".formatted(tenant.slug()));
        UUID id = UUID.fromString(json.readTree(created.getResponse().getContentAsByteArray()).get("id").asString());
        fake.script(id).pages.add(new SyncPage(
                List.of(ConnectorTestSupport.doc(tenant.slug(), "a", 1, "A")), List.of(),
                SyncCursor.START, false));

        assertThat(mvc.post().uri("/api/v1/admin/connectors/{id}/sync", id).with(ADMIN))
                .hasStatus(HttpStatus.ACCEPTED)
                .bodyJson().extractingPath("$.status").asString().isEqualTo("started");

        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(mvc.get().uri("/api/v1/admin/connectors/{id}", id).with(ADMIN)).bodyJson()
                        .extractingPath("$.sync.status").asString().isEqualTo("succeeded"));
        assertThat(mvc.get().uri("/api/v1/admin/connectors?tenant={t}", tenant.slug()).with(ADMIN)).hasStatusOk()
                .bodyJson().extractingPath("$[0].sync.lastRun.created").asNumber().isEqualTo(1);
    }

    UUID createFake(String body) {
        var created = create(body);
        return UUID.fromString(json.readTree(created.getResponse().getContentAsByteArray()).get("id").asString());
    }

    @Test
    void patchSecretsTestRunsAndReconcile() {
        UUID id = createFake("{\"tenant\": \"%s\", \"type\": \"fake\", \"name\": \"p\"}".formatted(tenant.slug()));

        var patched = mvc.patch().uri("/api/v1/admin/connectors/{id}", id).with(ADMIN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\": false, \"syncIntervalSeconds\": 120}").exchange();
        assertThat(patched).hasStatusOk()
                .bodyJson().isLenientlyEqualTo("{\"enabled\": false, \"syncIntervalSeconds\": 120}");
        assertThat(mvc.post().uri("/api/v1/admin/connectors/{id}/sync", id).with(ADMIN)).hasStatus(HttpStatus.CONFLICT);
        mvc.patch().uri("/api/v1/admin/connectors/{id}", id).with(ADMIN).contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\": true}").exchange();

        var secrets = mvc.put().uri("/api/v1/admin/connectors/{id}/secrets", id).with(ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"apiToken\": \"very-secret-token\"}").exchange();
        assertThat(secrets).hasStatusOk().bodyJson().extractingPath("$.secretNames").asArray().contains("apiToken");
        assertThat(secrets).body().asString().doesNotContain("very-secret-token");
        assertThat(mvc.put().uri("/api/v1/admin/connectors/{id}/secrets", id).with(ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"oauth.access_token\": \"x\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST);

        assertThat(mvc.post().uri("/api/v1/admin/connectors/{id}/test", id).with(ADMIN)).hasStatusOk()
                .bodyJson().extractingPath("$.ok").asBoolean().isTrue();

        assertThat(mvc.post().uri("/api/v1/admin/connectors/{id}/reconcile", id).with(ADMIN))
                .hasStatus(HttpStatus.ACCEPTED).bodyJson().extractingPath("$.mode").asString().isEqualTo("reconcile");
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(mvc.get().uri("/api/v1/admin/connectors/{id}/runs", id).with(ADMIN)).hasStatusOk()
                        .bodyJson().extractingPath("$[0].mode").asString().isEqualTo("reconcile"));
    }

    @Test
    void deletingAConnectorTombstonesItsDocuments() {
        UUID id = createFake("{\"tenant\": \"%s\", \"type\": \"fake\", \"name\": \"d\"}".formatted(tenant.slug()));
        fake.script(id).pages.add(new SyncPage(List.of(ConnectorTestSupport.doc(tenant.slug(), "a", 1, "A")), List.of(),
                SyncCursor.START, false));
        mvc.post().uri("/api/v1/admin/connectors/{id}/sync", id).with(ADMIN).exchange();
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(mvc.get().uri("/api/v1/admin/connectors/{id}", id).with(ADMIN)).bodyJson()
                        .extractingPath("$.documents.live").asNumber().isEqualTo(1));

        assertThat(mvc.delete().uri("/api/v1/admin/connectors/{id}", id).with(ADMIN)).hasStatusOk()
                .bodyJson().extractingPath("$.deletedDocuments").asNumber().isEqualTo(1);
        assertThat(mvc.get().uri("/api/v1/admin/connectors/{id}", id).with(ADMIN)).hasStatus(HttpStatus.NOT_FOUND);
    }

    @Test
    void oauthIsRefusedForNonOAuthConnectorsAndBadState() {
        UUID id = createFake("{\"tenant\": \"%s\", \"type\": \"fake\", \"name\": \"o\"}".formatted(tenant.slug()));
        assertThat(mvc.post().uri("/api/v1/admin/connectors/{id}/authorize", id).with(ADMIN))
                .hasStatus(HttpStatus.BAD_REQUEST);
        // the callback needs no login, but a forged state gets nowhere
        assertThat(mvc.get().uri("/api/v1/oauth/callback?state=forged&code=x")).hasStatus(HttpStatus.BAD_REQUEST);
    }

    @Test
    void webhookEndpointNeedsNoLoginButRefusesUnsupportedTypes() {
        UUID id = createFake("{\"tenant\": \"%s\", \"type\": \"fake\", \"name\": \"w\"}".formatted(tenant.slug()));
        // same answer as for a connector that doesn't exist or a bad signature: nothing to learn
        assertThat(mvc.post().uri("/api/v1/webhooks/{id}", id).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .hasStatus(HttpStatus.UNAUTHORIZED).bodyText().isEqualTo("invalid webhook");
        assertThat(mvc.post().uri("/api/v1/webhooks/{id}", UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON)
                .content("{}")).hasStatus(HttpStatus.UNAUTHORIZED).bodyText().isEqualTo("invalid webhook");
    }

    @Test
    void webhookBodiesOverOneMegabyteAreRefusedUnread() {
        UUID id = createFake("{\"tenant\": \"%s\", \"type\": \"fake\", \"name\": \"big\"}".formatted(tenant.slug()));
        byte[] big = new byte[1024 * 1024 + 1];
        assertThat(mvc.post().uri("/api/v1/webhooks/{id}", id).contentType(MediaType.APPLICATION_JSON).content(big))
                .hasStatus(HttpStatus.CONTENT_TOO_LARGE);
    }

    @Test
    void identitiesCanBeListedAndMappedByHand() {
        var user = jdbc.sql("INSERT INTO app_user (tenant_id, email, display_name) VALUES (?, 'm@kayzen.tech', 'M') RETURNING id")
                .param(tenant.id()).query(UUID.class).single();
        var identity = jdbc.sql("""
                INSERT INTO source_identity (tenant_id, source, kind, source_id, email) VALUES (?, 'fake', 'user', 'X1', 'x@other.test')
                RETURNING id""").param(tenant.id()).query(UUID.class).single();

        assertThat(mvc.get().uri("/api/v1/admin/identities?tenant={t}&unmapped=true", tenant.slug()).with(ADMIN))
                .hasStatusOk().bodyJson().extractingPath("$[0].sourceId").asString().isEqualTo("X1");
        assertThat(mvc.put().uri("/api/v1/admin/identities/{id}/mapping", identity).with(ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"userId\": \"" + user + "\"}"))
                .hasStatusOk().bodyJson().isLenientlyEqualTo("{\"mappingMethod\": \"manual\", \"mappingLocked\": true}");
    }

    @Test
    void unknownConnectorIs404() {
        assertThat(mvc.post().uri("/api/v1/admin/connectors/{id}/sync", UUID.randomUUID()).with(ADMIN))
                .hasStatus(HttpStatus.NOT_FOUND)
                .hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON);
    }
}
