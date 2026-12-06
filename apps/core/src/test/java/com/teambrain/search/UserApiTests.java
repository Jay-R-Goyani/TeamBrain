package com.teambrain.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import com.teambrain.AdminTokens;
import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.Users;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.PermissionFixtures.TestTenant;
import com.teambrain.permissions.PermissionFixtures;
import java.time.Duration;
import java.util.Arrays;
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
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.json.JsonMapper;

/** The HTTP contract: identity from the token only, permission-safe responses, consistent errors. */
@IntegrationTest
@AutoConfigureMockMvc
@Import(ConnectorTestSupport.class)
class UserApiTests {

    @Autowired
    MockMvcTester mvc;
    @Autowired
    JsonMapper json;
    @Autowired
    Documents documents;
    @Autowired
    IndexingService indexing;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    IdentityImport identityImport;
    @Autowired
    SourceIdentities sourceIdentities;
    @Autowired
    Users users;

    SearchWorld w;

    @BeforeEach
    void setUp() {
        w = new SearchWorld(new PermissionFixtures(jdbc, identityImport, sourceIdentities, users, documents), documents,
                indexing, jdbc);
    }

    RequestPostProcessor as(TestTenant t, String name) {
        return AdminTokens.employee(t.slug, t.ref(name).userId().toString());
    }

    @Test
    void identityComesOnlyFromTheToken() {
        assertThat(mvc.get().uri("/api/v1/search?q=travel").exchange()).hasStatus(HttpStatus.UNAUTHORIZED);
        // admin service tokens and tokens without a tenant aren't users
        assertThat(mvc.get().uri("/api/v1/search?q=travel").with(AdminTokens.admin()).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/me").with(AdminTokens.user()).exchange()).hasStatus(HttpStatus.FORBIDDEN);
        // a token issued to another client (a service account with the same claims) is nobody
        assertThat(mvc.get().uri("/api/v1/me").with(jwt().jwt(j -> j.subject(w.a.ref("ana").userId().toString())
                        .claim("tenant", w.a.slug).claim("azp", "some-service"))).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
        // a tenant A subject presented with tenant B's claim is nobody
        assertThat(mvc.get().uri("/api/v1/me").with(AdminTokens.employee(w.b.slug, w.a.ref("ana").userId().toString()))
                .exchange()).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/me").with(as(w.a, "ana")).exchange()).bodyJson()
                .isLenientlyEqualTo("{\"tenant\":\"%s\",\"email\":\"ana@x.test\"}".formatted(w.a.slug));
        // a disabled user's still-valid token stops working
        w.a.disable("ana");
        assertThat(mvc.get().uri("/api/v1/search?q=travel").with(as(w.a, "ana")).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
    }

    @Test
    void aSuspendedWorkspaceIsLockedOutOfTheWholeApiAndBackOnReactivation() {
        assertThat(mvc.get().uri("/api/v1/me").with(as(w.b, "bea")).exchange()).hasStatusOk();
        jdbc.sql("UPDATE tenant SET status = 'suspended' WHERE slug = ?").param(w.b.slug).update();
        for (String uri : java.util.List.of("/api/v1/me", "/api/v1/search?q=travel", "/api/v1/conversations",
                "/api/v1/agent/tools", "/api/v1/graph/entities?q=x")) {
            assertThat(mvc.get().uri(uri).with(as(w.b, "bea")).exchange()).as(uri).hasStatus(HttpStatus.FORBIDDEN);
        }
        assertThat(mvc.get().uri("/api/v1/workspace/overview").with(AdminTokens.workspaceAdmin(w.b.slug,
                w.b.ref("bea").userId().toString())).exchange()).hasStatus(HttpStatus.FORBIDDEN);
        jdbc.sql("UPDATE tenant SET status = 'active' WHERE slug = ?").param(w.b.slug).update();
        assertThat(mvc.get().uri("/api/v1/me").with(as(w.b, "bea")).exchange()).hasStatusOk();
    }

    @Test
    void thePlatformAdminApiOnlyTakesTokensOfTheAdminClient() {
        assertThat(mvc.get().uri("/api/v1/admin/indexing/status?tenant=" + w.a.slug).with(AdminTokens.admin()).exchange()).hasStatusOk();
        // the same role issued through another client of the realm (admin-cli allows password grants)
        assertThat(mvc.get().uri("/api/v1/admin/indexing/status?tenant=" + w.a.slug).with(AdminTokens.adminRoleFromAnotherClient()).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/admin/indexing/status?tenant=" + w.a.slug).with(as(w.a, "ana")).exchange()).hasStatus(HttpStatus.FORBIDDEN);
    }

    /** A token of the MCP server's device-grant client (apps/mcp-server), with the user's own realm roles. */
    RequestPostProcessor mcp(TestTenant t, String name, String... roles) {
        var authorities = Arrays.stream(roles).map(r -> new SimpleGrantedAuthority("ROLE_" + r))
                .toArray(SimpleGrantedAuthority[]::new);
        return jwt().jwt(j -> j.subject(t.ref(name).userId().toString()).claim("tenant", t.slug)
                .claim("azp", "teambrain-mcp")).authorities(authorities);
    }

    @Test
    void anMcpServerTokenIsTheSameUserWithTheSameAccess() {
        // the MCP server's client is a user-facing client like the web app...
        assertThat(mvc.get().uri("/api/v1/me").with(mcp(w.a, "ana")).exchange()).bodyJson()
                .isLenientlyEqualTo("{\"tenant\":\"%s\",\"email\":\"ana@x.test\",\"admin\":false}".formatted(w.a.slug));
        UUID payroll = w.doc(w.a, "payroll");
        assertThat(mvc.get().uri("/api/v1/documents/" + payroll).with(mcp(w.a, "hal")).exchange()).hasStatusOk();
        // ...and gets exactly that user's access: not one document, workspace or platform call more
        assertThat(mvc.get().uri("/api/v1/documents/" + payroll).with(mcp(w.a, "ana")).exchange())
                .hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.get().uri("/api/v1/search?q=bonus pool").with(mcp(w.a, "ana")).exchange()).hasStatusOk()
                .body().asString().doesNotContain(SearchWorld.PAYROLL);
        assertThat(mvc.get().uri("/api/v1/documents/" + payroll).with(mcp(w.b, "bea")).exchange())
                .hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.get().uri("/api/v1/workspace/overview").with(mcp(w.a, "ana")).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/admin/indexing/status?tenant=" + w.a.slug)
                .with(mcp(w.a, "ana", "teambrain-admin")).exchange()).hasStatus(HttpStatus.FORBIDDEN);
        // a workspace admin keeps their own role through it, for their own workspace only
        assertThat(mvc.get().uri("/api/v1/workspace/overview").with(mcp(w.b, "bea", "teambrain-workspace-admin"))
                .exchange()).hasStatusOk();
        // a disabled user's still-valid token stops working here too
        w.a.disable("hal");
        assertThat(mvc.get().uri("/api/v1/documents/" + payroll).with(mcp(w.a, "hal")).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
    }

    @Test
    void searchSuggestFiltersAndPreviewOverHttp() throws Exception {
        var result = mvc.get().uri("/api/v1/search?q=daily allowance&size=5").with(as(w.a, "ana")).exchange();
        assertThat(result).hasStatusOk().bodyJson().extractingPath("$.results[0].title").isEqualTo(SearchWorld.TRAVEL);
        assertThat(result).body().asString().doesNotContain("bonus pool").doesNotContain("tenantId");
        assertThat(mvc.get().uri("/api/v1/search/suggest?q=Pay").with(as(w.a, "hal")).exchange()).bodyJson()
                .extractingPath("$.suggestions").asArray().containsExactly(SearchWorld.PAYROLL);
        assertThat(mvc.get().uri("/api/v1/search/suggest?q=Pay").with(as(w.a, "ana")).exchange()).bodyJson()
                .extractingPath("$.suggestions").asArray().isEmpty();
        assertThat(mvc.get().uri("/api/v1/search/filters").with(as(w.a, "ana")).exchange()).hasStatusOk();
        UUID payroll = w.doc(w.a, "payroll");
        assertThat(mvc.get().uri("/api/v1/documents/" + payroll).with(as(w.a, "hal")).exchange()).hasStatusOk();
        // forbidden and nonexistent look the same
        var forbidden = mvc.get().uri("/api/v1/documents/" + payroll).with(as(w.a, "ana")).exchange();
        var missing = mvc.get().uri("/api/v1/documents/" + UUID.randomUUID()).with(as(w.a, "ana")).exchange();
        assertThat(forbidden).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(missing).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(forbidden.getResponse().getContentAsString().replace(payroll.toString(), ""))
                .isEqualTo(missing.getResponse().getContentAsString().replaceAll(
                        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", ""));
        assertThat(mvc.get().uri("/api/v1/documents/" + payroll).with(as(w.b, "bea")).exchange())
                .hasStatus(HttpStatus.NOT_FOUND);
    }

    @Test
    void inputIsValidated() {
        assertThat(mvc.get().uri("/api/v1/search?q=").with(as(w.a, "ana")).exchange()).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.get().uri("/api/v1/search?q=x&size=500").with(as(w.a, "ana")).exchange())
                .hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.get().uri("/api/v1/documents/not-a-uuid").with(as(w.a, "ana")).exchange())
                .hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.post().uri("/api/v1/answers").with(as(w.a, "ana")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"\"}").exchange()).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.post().uri("/api/v1/search/feedback").with(as(w.a, "ana")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"x\",\"rating\":\"great\"}").exchange()).hasStatus(HttpStatus.BAD_REQUEST);
    }

    @Test
    void askFollowUpCiteAndRateOverHttpButOnlyForTheOwner() throws Exception {
        var ask = mvc.post().uri("/api/v1/answers").with(as(w.a, "ana")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"What is the daily allowance for domestic travel?\"}").exchange();
        assertThat(ask).hasStatusOk().bodyJson().extractingPath("$.status").isEqualTo("ANSWERED");
        var body = json.readTree(ask.getResponse().getContentAsString());
        String conversation = body.get("conversationId").asString();
        String message = body.get("messageId").asString();
        assertThat(body.get("citations").get(0).get("title").asString()).isEqualTo(SearchWorld.TRAVEL);

        var follow = mvc.post().uri("/api/v1/answers").with(as(w.a, "ana")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"and hotels?\",\"conversationId\":\"" + conversation + "\"}").exchange();
        assertThat(follow).hasStatusOk().bodyJson().extractingPath("$.conversationId").isEqualTo(conversation);

        assertThat(mvc.get().uri("/api/v1/conversations/" + conversation).with(as(w.a, "ana")).exchange()).hasStatusOk()
                .bodyJson().extractingPath("$.messages").asArray().hasSize(4);
        assertThat(mvc.get().uri("/api/v1/answers/" + message + "/citations/1").with(as(w.a, "ana")).exchange())
                .hasStatusOk();
        for (var other : new RequestPostProcessor[] {as(w.a, "hal"), as(w.b, "bea")}) {
            assertThat(mvc.get().uri("/api/v1/conversations/" + conversation).with(other).exchange())
                    .hasStatus(HttpStatus.NOT_FOUND);
            assertThat(mvc.get().uri("/api/v1/answers/" + message + "/citations/1").with(other).exchange())
                    .hasStatus(HttpStatus.NOT_FOUND);
            // same problem-details shape as every other error
            assertThat(mvc.post().uri("/api/v1/answers/" + message + "/feedback").with(other)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":\"helpful\"}").exchange())
                    .hasStatus(HttpStatus.NOT_FOUND).bodyJson().extractingPath("$.status").isEqualTo(404);
            assertThat(mvc.delete().uri("/api/v1/conversations/" + conversation).with(other).exchange())
                    .hasStatus(HttpStatus.NOT_FOUND);
        }
        assertThat(mvc.post().uri("/api/v1/answers/" + message + "/feedback").with(as(w.a, "ana"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":\"helpful\"}").exchange())
                .hasStatus(HttpStatus.CREATED);
        assertThat(mvc.delete().uri("/api/v1/conversations/" + conversation).with(as(w.a, "ana")).exchange())
                .hasStatus(HttpStatus.NO_CONTENT);
    }

    @Test
    void streamingSendsStagesThenTheValidatedAnswer() throws Exception {
        var result = mvc.post().uri("/api/v1/answers/stream").with(as(w.a, "ana")).contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .content("{\"question\":\"What is the daily allowance for domestic travel?\"}").exchange();
        // the emitter completes on another thread; wait for the final event
        Awaitility.await().atMost(Duration.ofSeconds(20))
                .until(() -> result.getResponse().getContentAsString().contains("event:answer"));
        String stream = result.getResponse().getContentAsString();
        assertThat(stream).contains("event:stage").contains("event:delta").contains("event:answer")
                .contains("\"status\":\"ANSWERED\"");
        assertThat(stream.indexOf("event:answer")).isGreaterThan(stream.indexOf("event:delta"));
    }

    @Test
    void openApiContractIsPublishedWithoutData() {
        var docs = mvc.get().uri("/v3/api-docs").exchange();
        assertThat(docs).hasStatusOk();
        assertThat(docs).body().asString().contains("/api/v1/search").contains("/api/v1/answers/stream")
                .contains("/api/v1/documents/{id}");
    }

    @Test
    void onlyTheOwnerCanRenameAConversation() throws Exception {
        var asked = mvc.post().uri("/api/v1/answers").with(as(w.a, "ana")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"What is the domestic travel allowance?\"}").exchange();
        String conversation = json.readTree(asked.getResponse().getContentAsString()).get("conversationId").asString();
        for (var other : new RequestPostProcessor[] {as(w.a, "hal"), as(w.b, "bea")}) {
            assertThat(mvc.patch().uri("/api/v1/conversations/" + conversation).with(other)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"mine now\"}").exchange())
                    .hasStatus(HttpStatus.NOT_FOUND);
        }
        assertThat(mvc.patch().uri("/api/v1/conversations/" + conversation).with(as(w.a, "ana"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\" \"}").exchange())
                .hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.patch().uri("/api/v1/conversations/" + conversation).with(as(w.a, "ana"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Travel allowance\"}").exchange())
                .hasStatusOk().bodyJson().extractingPath("$.title").isEqualTo("Travel allowance");
    }
}
