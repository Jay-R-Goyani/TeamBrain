package com.teambrain.graph;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.AdminTokens;
import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.indexing.IndexingService;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@IntegrationTest
@AutoConfigureMockMvc
@Import(ConnectorTestSupport.class)
class GraphApiTests {

    @Autowired
    MockMvcTester mvc;
    @Autowired
    IdentityImport identity;
    @Autowired
    Documents documents;
    @Autowired
    IndexingService indexing;
    @Autowired
    GraphProcessing processing;
    @Autowired
    KnowledgeGraph graph;
    @Autowired
    JdbcClient jdbc;

    GraphWorld w;

    @BeforeEach
    void setUp() {
        w = new GraphWorld(identity, documents, indexing, processing, jdbc);
    }

    RequestPostProcessor as(GraphWorld.Company c, String first) {
        return AdminTokens.employee(c.slug, c.ref(first).userId().toString());
    }

    @Test
    void expertsComeWithStrengthReasonsAndSources() {
        var response = mvc.get().uri("/api/v1/experts?q={q}", "Who knows Kafka?").with(as(w.a, "kamala")).exchange();
        assertThat(response).hasStatusOk();
        var json = assertThat(response).bodyJson();
        json.extractingPath("$.topics[0].name").isEqualTo("Kafka");
        json.extractingPath("$.insufficient").isEqualTo(false);
        json.extractingPath("$.experts[0].name").isEqualTo("Shaurya Loke");
        json.extractingPath("$.experts[0].strength").isEqualTo("strong");
        json.extractingPath("$.experts[0].reasons[0].kind").isEqualTo("owner");
        json.extractingPath("$.experts[0].reasons[0].documentId").isNotNull();

        var weak = mvc.get().uri("/api/v1/experts?q={q}", "Who is our Kubernetes expert?").with(as(w.a, "kamala")).exchange();
        assertThat(weak).bodyJson().extractingPath("$.message").isEqualTo(ExpertFinder.NOT_ENOUGH);
    }

    @Test
    void inputIsValidated() {
        assertThat(mvc.get().uri("/api/v1/experts?q= ").with(as(w.a, "kamala")).exchange()).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.get().uri("/api/v1/experts?q=kafka&limit=11").with(as(w.a, "kamala")).exchange())
                .hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.get().uri("/api/v1/graph/entities?q=atlas&type=PLANET").with(as(w.a, "kamala")).exchange())
                .hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.get().uri("/api/v1/graph/entities/not-a-uuid").with(as(w.a, "kamala")).exchange())
                .hasStatus(HttpStatus.BAD_REQUEST);
    }

    @Test
    void entitiesOfAnotherCompanyOrUnreadableOnesAreNotFound() {
        var kamala = w.a.ref("kamala");
        UUID atlasB = graph.search(w.b.ref("bea"), "Atlas", EntityType.PROJECT, 1).getFirst().id();
        UUID nimbus = graph.search(w.a.ref("isha"), "Nimbus", EntityType.PROJECT, 1).getFirst().id();
        UUID atlasA = graph.search(kamala, "Atlas", EntityType.PROJECT, 1).getFirst().id();

        assertThat(mvc.get().uri("/api/v1/graph/entities/{id}", atlasA).with(as(w.a, "kamala")).exchange()).hasStatusOk()
                .bodyJson().extractingPath("$.type").isEqualTo("PROJECT");
        assertThat(mvc.get().uri("/api/v1/graph/entities/{id}/related", atlasA).with(as(w.a, "kamala")).exchange())
                .hasStatusOk().bodyJson().extractingPath("$[0].entity.name").isEqualTo("Payment Modernization");
        for (UUID hidden : new UUID[] {atlasB, nimbus}) {
            assertThat(mvc.get().uri("/api/v1/graph/entities/{id}", hidden).with(as(w.a, "kamala")).exchange())
                    .hasStatus(HttpStatus.NOT_FOUND);
            assertThat(mvc.get().uri("/api/v1/graph/entities/{id}/related", hidden).with(as(w.a, "kamala")).exchange())
                    .hasStatus(HttpStatus.NOT_FOUND);
        }
        // a token for someone who isn't a TeamBrain user gets nothing
        assertThat(mvc.get().uri("/api/v1/experts?q=kafka").with(AdminTokens.employee(w.a.slug, UUID.randomUUID().toString()))
                .exchange()).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/graph/entities?q=atlas").exchange()).hasStatus(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void workspaceAdminsSeeGraphProcessingAndCanReprocess() {
        var admin = AdminTokens.workspaceAdmin(w.a.slug, w.a.ref("kamala").userId().toString());
        var status = assertThat(mvc.get().uri("/api/v1/workspace/graph").with(admin).exchange());
        status.hasStatusOk();
        status.bodyJson().extractingPath("$.entities.PROJECT").asNumber().satisfies(n -> assertThat(n.intValue()).isGreaterThanOrEqualTo(3));
        status.bodyJson().extractingPath("$.documents.pending").isEqualTo(0);
        status.bodyJson().extractingPath("$.extractorVersion").isEqualTo("rules-v3");
        assertThat(mvc.post().uri("/api/v1/workspace/graph/reprocess").with(admin).exchange()).hasStatus(HttpStatus.ACCEPTED);
        assertThat(processing.status(w.a.id).documents().get("pending")).isPositive();
        // employees don't get the admin view
        assertThat(mvc.get().uri("/api/v1/workspace/graph").with(as(w.a, "kamala")).exchange()).hasStatus(HttpStatus.FORBIDDEN);
    }
}
