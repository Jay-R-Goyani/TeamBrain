package com.teambrain.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

import com.teambrain.AdminTokens;
import com.teambrain.IntegrationTest;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.SourceIdentityBatch;
import com.teambrain.identity.Users;
import com.teambrain.observability.RequestTraces;
import com.teambrain.permissions.AccessPrincipals;
import com.teambrain.permissions.PermissionFixtures;
import com.teambrain.permissions.PermissionFixtures.TestTenant;
import com.teambrain.permissions.UserRef;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * A real company's people get in without the Kayzen seed: just-in-time accounts on first sign-in, and
 * a directory import by the workspace administrator. Neither may take over someone else's account.
 */
@IntegrationTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "teambrain.auth.auto-provision=true")
class DirectoryAndProvisioningTests {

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
    AccessPrincipals principals;
    @Autowired
    MeterRegistry meters;
    @Autowired
    RequestTraces traces;

    TestTenant t;

    @BeforeEach
    void setUp() {
        var fixtures = new PermissionFixtures(jdbc, identityImport, sourceIdentities, users, documents);
        t = fixtures.tenant("dir");
        t.group("eng").member("eng", "admin").sync();
    }

    static RequestPostProcessor signIn(String tenant, String subject, String email, boolean verified) {
        return jwt().jwt(j -> j.subject(subject).claim("tenant", tenant).claim("azp", "teambrain-web")
                .claim("email", email).claim("email_verified", verified).claim("name", "New Person"));
    }

    RequestPostProcessor admin() {
        return AdminTokens.workspaceAdmin(t.slug, t.ref("admin").userId().toString());
    }

    UUID userId(String email) {
        return jdbc.sql("SELECT id FROM app_user WHERE tenant_id = ? AND email = ?").params(t.id, email)
                .query(UUID.class).single();
    }

    @Test
    void aFirstSignInWithAVerifiedEmailCreatesTheUserAndMapsTheirSourceAccounts() {
        // a Slack account with that verified address was synced before the person ever signed in
        t.source("slack", new SourceIdentityBatch(List.of(new SourceIdentityBatch.User("U42", "new@corp.test", true,
                "New", true, Map.of())), List.of(), List.of()));
        String subject = UUID.randomUUID().toString();

        assertThat(mvc.get().uri("/api/v1/me").with(signIn(t.slug, subject, "New@Corp.test", true)).exchange())
                .hasStatusOk().bodyJson().isLenientlyEqualTo("{\"email\":\"new@corp.test\"}");

        var ref = new UserRef(t.id, userId("new@corp.test"));
        assertThat(principals.principalsOf(ref).principals()).contains("i:" + t.slug + ":slack:U42",
                "u:" + t.slug + ":new@corp.test", "t:" + t.slug + ":all");
        // the next request finds the same user, nothing is created twice
        assertThat(mvc.get().uri("/api/v1/me").with(signIn(t.slug, subject, "new@corp.test", true)).exchange())
                .hasStatusOk();
        assertThat(jdbc.sql("SELECT count(*) FROM app_user WHERE tenant_id = ? AND email = 'new@corp.test'")
                .param(t.id).query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_event WHERE tenant_id = ? AND action = 'user.provisioned'")
                .param(t.id).query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void unverifiedEmailsUnknownWorkspacesAndOtherClientsGetNoAccount() {
        assertThat(mvc.get().uri("/api/v1/me").with(signIn(t.slug, UUID.randomUUID().toString(), "x@corp.test", false))
                .exchange()).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/me").with(signIn("no-such-workspace", UUID.randomUUID().toString(),
                "y@corp.test", true)).exchange()).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/me").with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString())
                .claim("tenant", t.slug).claim("azp", "some-service").claim("email", "z@corp.test")
                .claim("email_verified", true))).exchange()).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(jdbc.sql("SELECT count(*) FROM app_user WHERE tenant_id = ? AND email LIKE '%@corp.test'")
                .param(t.id).query(Integer.class).single()).isZero();
    }

    @Test
    void anAccountAlreadySignedInUnderAnotherSubjectIsNeverTakenOver() {
        // "admin" was imported with a subject; someone else presenting the same verified email is refused
        assertThat(mvc.get().uri("/api/v1/me").with(signIn(t.slug, UUID.randomUUID().toString(), t.email("admin"),
                true)).exchange()).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(jdbc.sql("SELECT idp_subject FROM app_user WHERE tenant_id = ? AND email = ?")
                .params(t.id, t.email("admin")).query(String.class).single())
                .isEqualTo(t.ref("admin").userId().toString());
    }

    @Test
    void aDisabledUserStaysOut() {
        String subject = UUID.randomUUID().toString();
        mvc.get().uri("/api/v1/me").with(signIn(t.slug, subject, "gone@corp.test", true)).exchange();
        users.setStatus(t.id, userId("gone@corp.test"), "disabled");
        assertThat(mvc.get().uri("/api/v1/me").with(signIn(t.slug, subject, "gone@corp.test", true)).exchange())
                .hasStatus(HttpStatus.FORBIDDEN);
    }

    @Test
    void theDirectoryImportCreatesPeopleAndTeamsAndTheirFirstSignInBindsToThem() {
        String csv = """
                Email,Name,Title,Teams
                priya@corp.test,Priya Shah,Engineer,eng;eng-platform
                "omar@corp.test","Omar, Jr.",HR partner,hr
                """;
        assertThat(mvc.post().uri("/api/v1/workspace/directory").with(admin()).contentType("text/csv").content(csv)
                .exchange()).hasStatusOk().bodyJson().isLenientlyEqualTo("{\"people\":2,\"created\":2}");

        var priya = new UserRef(t.id, userId("priya@corp.test"));
        assertThat(principals.principalsOf(priya).principals()).contains("g:" + t.slug + ":eng",
                "g:" + t.slug + ":eng-platform");
        assertThat(jdbc.sql("SELECT display_name FROM app_user WHERE tenant_id = ? AND email = 'omar@corp.test'")
                .param(t.id).query(String.class).single()).isEqualTo("Omar, Jr.");
        // the admin, who isn't in the file, keeps their team
        assertThat(principals.principalsOf(t.ref("admin")).principals()).contains("g:" + t.slug + ":eng");

        // Priya's first sign-in is bound to the imported user (same id, so her teams apply)
        String subject = UUID.randomUUID().toString();
        assertThat(mvc.get().uri("/api/v1/me").with(signIn(t.slug, subject, "priya@corp.test", true)).exchange())
                .hasStatusOk();
        assertThat(jdbc.sql("SELECT idp_subject FROM app_user WHERE tenant_id = ? AND id = ?")
                .params(t.id, priya.userId()).query(String.class).single()).isEqualTo(subject);
    }

    @Test
    void reimportingReplacesTheListedPeoplesTeamsAndCanDisableEveryoneElseButTheImporter() {
        mvc.post().uri("/api/v1/workspace/directory").with(admin()).contentType("text/csv")
                .content("email,teams\npriya@corp.test,eng\nomar@corp.test,hr\n").exchange();
        var result = mvc.post().uri("/api/v1/workspace/directory?disableMissing=true").with(admin())
                .contentType("text/csv").content("email,teams\npriya@corp.test,finance\n").exchange();

        assertThat(result).hasStatusOk().bodyJson().isLenientlyEqualTo("{\"created\":0,\"disabled\":1}");
        assertThat(principals.principalsOf(new UserRef(t.id, userId("priya@corp.test"))).principals())
                .contains("g:" + t.slug + ":finance").doesNotContain("g:" + t.slug + ":eng");
        assertThat(users.find(t.id, userId("omar@corp.test")).orElseThrow().status()).isEqualTo("disabled");
        assertThat(users.find(t.id, t.ref("admin").userId()).orElseThrow().status()).isEqualTo("active");
    }

    @Test
    void theImportIsForWorkspaceAdminsOfTheirOwnWorkspaceAndRejectsBadInput() {
        mvc.post().uri("/api/v1/workspace/directory").with(admin()).contentType("text/csv")
                .content("email\nmember@corp.test\n").exchange();
        var member = users.find(t.id, userId("member@corp.test")).orElseThrow();
        assertThat(mvc.post().uri("/api/v1/workspace/directory")
                .with(AdminTokens.employee(t.slug, t.ref("admin").userId().toString())).contentType("text/csv")
                .content("email\nx@corp.test\n").exchange()).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(member.status()).isEqualTo("active");

        for (String bad : List.of("name\nNo Email\n", "email\nnot-an-email\n", "email,teams\na@corp.test,Bad/Key\n",
                "email\na@corp.test\nA@corp.test\n")) {
            assertThat(mvc.post().uri("/api/v1/workspace/directory").with(admin()).contentType("text/csv")
                    .content(bad).exchange()).as(bad).hasStatus(HttpStatus.BAD_REQUEST);
        }
        // JSON form, with a team tree
        assertThat(mvc.post().uri("/api/v1/workspace/directory").with(admin()).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"people":[{"email":"lee@corp.test","name":"Lee","teams":["eng-data"]}],
                         "teams":[{"key":"eng-data","name":"Data","parent":"eng"}]}""").exchange()).hasStatusOk();
        assertThat(principals.principalsOf(new UserRef(t.id, userId("lee@corp.test"))).principals())
                .contains("g:" + t.slug + ":eng-data", "g:" + t.slug + ":eng");
    }

    double count(String name, String tag, String value) {
        var c = meters.find(name).tag(tag, value).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void signInsAndImportsAreCountedAndAnImportIsAStepOfItsRequest() {
        double created = count("teambrain.users.provisioned", "outcome", "created");
        double linked = count("teambrain.users.provisioned", "outcome", "linked");
        double unverified = count("teambrain.users.provisioned", "outcome", "refused_unverified");
        double taken = count("teambrain.users.provisioned", "outcome", "refused_taken");
        double imports = meters.counter("teambrain.directory.imports").count();
        double peopleCreated = count("teambrain.directory.people", "change", "created");
        double peopleDisabled = count("teambrain.directory.people", "change", "disabled");

        String first = UUID.randomUUID().toString();
        mvc.get().uri("/api/v1/me").with(signIn(t.slug, first, "metrics@corp.test", true)).exchange();
        mvc.get().uri("/api/v1/me").with(signIn(t.slug, UUID.randomUUID().toString(), "unverified@corp.test", false))
                .exchange();
        mvc.get().uri("/api/v1/me").with(signIn(t.slug, UUID.randomUUID().toString(), "metrics@corp.test", true))
                .exchange();
        var imported = mvc.post().uri("/api/v1/workspace/directory?disableMissing=true").with(admin())
                .contentType("text/csv").content("email,teams\nnewcomer@corp.test,eng\n").exchange();
        assertThat(imported).hasStatusOk();
        mvc.get().uri("/api/v1/me").with(signIn(t.slug, UUID.randomUUID().toString(), "newcomer@corp.test", true))
                .exchange();

        assertThat(count("teambrain.users.provisioned", "outcome", "created")).isEqualTo(created + 1);
        assertThat(count("teambrain.users.provisioned", "outcome", "refused_unverified")).isEqualTo(unverified + 1);
        assertThat(count("teambrain.users.provisioned", "outcome", "refused_taken")).isEqualTo(taken + 1);
        assertThat(count("teambrain.users.provisioned", "outcome", "linked")).isEqualTo(linked + 1);
        assertThat(meters.counter("teambrain.directory.imports").count()).isEqualTo(imports + 1);
        assertThat(count("teambrain.directory.people", "change", "created")).isEqualTo(peopleCreated + 1);
        // everyone not in the file but the importer: the user created by the first sign-in
        assertThat(count("teambrain.directory.people", "change", "disabled")).isEqualTo(peopleDisabled + 1);

        String requestId = imported.getResponse().getHeader("X-Request-Id");
        var trace = Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> traces.recent(t.id,
                new RequestTraces.Filter(null, null, false, false, null, requestId), 1).stream().findFirst()
                .flatMap(r -> traces.trace(t.id, r.traceId())).orElse(null), tr -> tr != null && tr.spans().size() > 1);
        assertThat(trace.request().route()).isEqualTo("/api/v1/workspace/directory");
        var step = trace.spans().stream().filter(sp -> sp.name().equals("directory import")).findFirst().orElseThrow();
        assertThat(step.attributes()).containsEntry("directory.people", 1).containsEntry("directory.created", 1)
                .containsEntry("directory.disabled", 1);
        assertThat(step.attributes().toString()).doesNotContain("newcomer");
    }
}
