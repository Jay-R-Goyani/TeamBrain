package com.teambrain.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.connectors.FakeConnectorFactory;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import java.time.Duration;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@AutoConfigureMockMvc
@Import(ConnectorTestSupport.class)
class ConnectorAdminApiTests {

    @Autowired
    MockMvcTester mvc;

    @Autowired
    Tenants tenants;

    @Autowired
    FakeConnectorFactory fake;

    @Autowired
    JsonMapper json;

    Tenant tenant;

    @BeforeEach
    void setUp() {
        tenant = ConnectorTestSupport.newTenant(tenants);
    }

    MvcTestResult create(String body) {
        return mvc.post().uri("/api/v1/admin/connectors").contentType(MediaType.APPLICATION_JSON).content(body)
                .exchange();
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
    void secondConnectorOfSameTypeConflicts() {
        String body = "{\"tenant\": \"%s\", \"type\": \"fake\", \"name\": \"one\"}".formatted(tenant.slug());
        assertThat(create(body)).hasStatus(HttpStatus.CREATED);
        assertThat(create(body.replace("one", "two"))).hasStatus(HttpStatus.CONFLICT);
    }

    @Test
    void syncRunsInBackgroundAndStatusCanBePolled() {
        var created = create("{\"tenant\": \"%s\", \"type\": \"fake\", \"name\": \"s\"}".formatted(tenant.slug()));
        UUID id = UUID.fromString(json.readTree(created.getResponse().getContentAsByteArray()).get("id").asString());
        fake.script(id).pages.add(new com.teambrain.connectors.spi.SyncPage(
                java.util.List.of(ConnectorTestSupport.doc(tenant.slug(), "a", 1, "A")), java.util.List.of(),
                com.teambrain.connectors.spi.SyncCursor.START, false));

        assertThat(mvc.post().uri("/api/v1/admin/connectors/{id}/sync", id))
                .hasStatus(HttpStatus.ACCEPTED)
                .bodyJson().extractingPath("$.status").asString().isEqualTo("started");

        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(mvc.get().uri("/api/v1/admin/connectors/{id}", id)).bodyJson()
                        .extractingPath("$.sync.status").asString().isEqualTo("succeeded"));
        assertThat(mvc.get().uri("/api/v1/admin/connectors?tenant={t}", tenant.slug())).hasStatusOk()
                .bodyJson().extractingPath("$[0].sync.lastRun.created").asNumber().isEqualTo(1);
    }

    @Test
    void unknownConnectorIs404() {
        assertThat(mvc.post().uri("/api/v1/admin/connectors/{id}/sync", UUID.randomUUID()))
                .hasStatus(HttpStatus.NOT_FOUND)
                .hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON);
    }
}
