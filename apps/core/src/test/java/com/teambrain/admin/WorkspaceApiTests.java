package com.teambrain.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.AdminTokens;
import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.connectors.CreateConnector;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.Users;
import com.teambrain.permissions.PermissionFixtures;
import com.teambrain.permissions.PermissionFixtures.TestTenant;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** A company's own admin API: only admins, only their own workspace, real numbers. */
@IntegrationTest
@AutoConfigureMockMvc
@Import(ConnectorTestSupport.class)
class WorkspaceApiTests {

    // generated sample datasets live side by side; tests add one per tenant they connect
    static final Path SAMPLES;

    static {
        try {
            SAMPLES = Files.createTempDirectory("samples");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void sampleData(DynamicPropertyRegistry registry) {
        registry.add("teambrain.kayzen.data-dir", () -> SAMPLES.resolve("kayzen-technology").toString());
    }

    @Autowired
    MockMvcTester mvc;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    IdentityImport identityImport;
    @Autowired
    SourceIdentities sourceIdentities;
    @Autowired
    Users users;
    @Autowired
    Documents documents;
    @Autowired
    ConnectorService connectors;

    TestTenant a;
    TestTenant b;

    @BeforeEach
    void setUp() {
        var fixtures = new PermissionFixtures(jdbc, identityImport, sourceIdentities, users, documents);
        a = fixtures.tenant("wa");
        a.group("ops").member("ops", "olga").user("emil");
        a.sync();
        b = fixtures.tenant("wb");
        b.user("bob");
        b.sync();
    }

    RequestPostProcessor admin(TestTenant t, String name) {
        return AdminTokens.workspaceAdmin(t.slug, t.ref(name).userId().toString());
    }

    @Test
    void onlyWorkspaceAdminsWithAnActiveUserGetIn() {
        assertThat(mvc.get().uri("/api/v1/workspace/overview").exchange()).hasStatus(HttpStatus.UNAUTHORIZED);
        // an employee without the role
        assertThat(mvc.get().uri("/api/v1/workspace/overview")
                .with(AdminTokens.employee(a.slug, a.ref("emil").userId().toString())).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
        // the global operator role is a different thing
        assertThat(mvc.get().uri("/api/v1/workspace/overview").with(AdminTokens.admin()).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
        // the role with a subject that isn't a user of the token's tenant
        assertThat(mvc.get().uri("/api/v1/workspace/overview")
                .with(AdminTokens.workspaceAdmin(a.slug, b.ref("bob").userId().toString())).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/workspace/overview").with(admin(a, "olga")).exchange()).hasStatusOk();
    }

    @Test
    void overviewCountsComeFromTheWorkspacesOwnData() {
        var body = mvc.get().uri("/api/v1/workspace/overview").with(admin(a, "olga")).exchange();
        assertThat(body).hasStatusOk();
        assertThat(body).bodyJson().extractingPath("$.workspace.slug").isEqualTo(a.slug);
        assertThat(body).bodyJson().extractingPath("$.users.active").isEqualTo(2);
        assertThat(body).bodyJson().extractingPath("$.groups").isEqualTo(1);
        assertThat(body).bodyJson().extractingPath("$.sources.total").isEqualTo(0);
        assertThat(body).bodyJson().extractingPath("$.workspace.demo").isEqualTo(false);
    }

    @Test
    void anotherWorkspacesConnectorsAndPeopleAreNotFound() {
        var other = connectors.create(new CreateConnector(b.slug, "fake", "B's source", Map.of(), Map.of(), true, null));
        var bob = b.ref("bob").userId();
        assertThat(mvc.get().uri("/api/v1/workspace/connectors").with(admin(a, "olga")).exchange())
                .bodyJson().extractingPath("$").asArray().isEmpty();
        assertThat(mvc.post().uri("/api/v1/workspace/connectors/" + other.id() + "/sync").with(admin(a, "olga"))
                .exchange()).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.get().uri("/api/v1/workspace/connectors/" + other.id() + "/runs").with(admin(a, "olga"))
                .exchange()).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.patch().uri("/api/v1/workspace/connectors/" + other.id()).with(admin(a, "olga"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}").exchange())
                .hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.delete().uri("/api/v1/workspace/connectors/" + other.id()).with(admin(a, "olga")).exchange())
                .hasStatus(HttpStatus.NOT_FOUND);
        assertThat(connectors.get(other.id()).enabled()).isTrue();
        assertThat(mvc.put().uri("/api/v1/workspace/users/" + bob + "/status").with(admin(a, "olga"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"disabled\"}").exchange())
                .hasStatus(HttpStatus.NOT_FOUND);
        assertThat(users.find(b.id, bob).orElseThrow().status()).isEqualTo("active");
        assertThat(mvc.get().uri("/api/v1/workspace/users").with(admin(a, "olga")).exchange())
                .bodyJson().extractingPath("$[*].email").asArray().containsExactlyInAnyOrder(a.email("olga"), a.email("emil"));
    }

    @Test
    void connectingSampleDataStartsASyncAndShowsTheSource() throws IOException {
        // no dataset generated for this workspace: not offered
        assertThat(mvc.post().uri("/api/v1/workspace/connectors").with(admin(a, "olga"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"kayzen\"}").exchange())
                .hasStatus(HttpStatus.BAD_REQUEST);
        Path dataset = Files.createDirectories(SAMPLES.resolve(a.slug).resolve("objects"));
        Files.writeString(dataset.getParent().resolve("tenant.json"), "{\"slug\":\"" + a.slug + "\"}");
        for (String f : new String[] {"documents.jsonl", "tickets.jsonl", "chats.jsonl"}) {
            Files.writeString(dataset.resolve(f), "");
        }
        assertThat(mvc.get().uri("/api/v1/workspace/integrations").with(admin(a, "olga")).exchange())
                .bodyJson().extractingPath("$[?(@.type == 'kayzen')].status").asArray().containsExactly("available");
        var created = mvc.post().uri("/api/v1/workspace/connectors").with(admin(a, "olga"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"kayzen\",\"config\":{\"path\":\"/etc\"}}").exchange();
        assertThat(created).hasStatus(HttpStatus.CREATED);
        assertThat(created).bodyJson().extractingPath("$.authorizeUrl").isNull();
        // the path comes from the server, never from the request
        var view = connectors.list(a.slug).getFirst();
        assertThat(view.config().get("path")).isEqualTo(dataset.getParent().toString());
        assertThat(mvc.get().uri("/api/v1/me").with(admin(a, "olga")).exchange()).bodyJson()
                .extractingPath("$.demo").isEqualTo(true);
        // a coming-soon source can't be connected
        assertThat(mvc.post().uri("/api/v1/workspace/connectors").with(admin(a, "olga"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"github\"}").exchange())
                .hasStatus(HttpStatus.BAD_REQUEST);
    }

    @Test
    void adminsCantDisableThemselvesButCanDisableOthers() {
        var olga = a.ref("olga").userId();
        var emil = a.ref("emil").userId();
        assertThat(mvc.put().uri("/api/v1/workspace/users/" + olga + "/status").with(admin(a, "olga"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"disabled\"}").exchange())
                .hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.put().uri("/api/v1/workspace/users/" + emil + "/status").with(admin(a, "olga"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"disabled\"}").exchange())
                .hasStatusOk().bodyJson().extractingPath("$.status").isEqualTo("disabled");
        assertThat(mvc.get().uri("/api/v1/me").with(AdminTokens.employee(a.slug, emil.toString())).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
    }

    @Test
    void meSaysWhichWorkspaceAndWhetherTheUserAdministersIt() {
        var me = mvc.get().uri("/api/v1/me").with(AdminTokens.employee(a.slug, a.ref("emil").userId().toString()))
                .exchange();
        assertThat(me).bodyJson().extractingPath("$.admin").isEqualTo(false);
        assertThat(me).bodyJson().extractingPath("$.workspaceName").isEqualTo(
                jdbc.sql("SELECT name FROM tenant WHERE id = ?").param(a.id).query(String.class).single());
        assertThat(mvc.get().uri("/api/v1/me").with(admin(a, "olga")).exchange()).bodyJson()
                .extractingPath("$.admin").isEqualTo(true);
    }

    @Test
    void oauthCallbackSendsBrowsersBackToTheConnectionsPage() {
        var browser = mvc.get().uri("/api/v1/oauth/callback?error=access_denied").accept(MediaType.TEXT_HTML).exchange();
        assertThat(browser).hasStatus(HttpStatus.FOUND);
        assertThat(browser.getResponse().getHeader("Location"))
                .startsWith("http://localhost:5173/admin/connections?error=").contains("access_denied");
        assertThat(mvc.get().uri("/api/v1/oauth/callback?state=" + UUID.randomUUID() + "&code=x")
                .accept(MediaType.TEXT_HTML).exchange()).hasStatus(HttpStatus.FOUND);
        // scripts keep getting JSON errors
        assertThat(mvc.get().uri("/api/v1/oauth/callback?error=access_denied").accept(MediaType.APPLICATION_JSON)
                .exchange()).hasStatus(HttpStatus.BAD_REQUEST);
    }
}
