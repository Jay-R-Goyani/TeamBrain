package com.teambrain.graph;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.Documents;
import com.teambrain.graph.ExpertFinder.Expert;
import com.teambrain.graph.KnowledgeGraph.EntityRef;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.Users;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.UserRef;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
@Import(ConnectorTestSupport.class)
class GraphTests {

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
    ExpertFinder experts;
    @Autowired
    Users users;
    @Autowired
    JdbcClient jdbc;

    GraphWorld w;

    @BeforeEach
    void setUp() {
        w = new GraphWorld(identity, documents, indexing, processing, jdbc);
    }

    UUID entity(UserRef user, String name, EntityType type) {
        return graph.search(user, name, type, 5).stream().filter(e -> e.name().equals(name)).findFirst()
                .map(EntityRef::id).orElse(null);
    }

    List<String> names(ExpertFinder.Result result) {
        return result.experts().stream().map(Expert::name).toList();
    }

    Map<String, Long> counts(UUID tenant) {
        return Map.of(
                "entities", jdbc.sql("SELECT count(*) FROM graph_entity WHERE tenant_id = ?").param(tenant).query(Long.class).single(),
                "edges", jdbc.sql("SELECT count(*) FROM graph_edge WHERE tenant_id = ?").param(tenant).query(Long.class).single(),
                "evidence", jdbc.sql("SELECT count(*) FROM graph_evidence WHERE tenant_id = ?").param(tenant)
                        .query(Long.class).single());
    }

    @Test
    void aProjectHasItsTechnologiesOwnersAndTeamWithEvidence() {
        var kamala = w.a.ref("kamala");
        UUID atlas = entity(kamala, "Project Atlas", EntityType.PROJECT);
        var view = graph.entity(kamala, atlas).orElseThrow();
        assertThat(view.relationships()).anySatisfy(r -> {
            assertThat(r.type()).isEqualTo(Relation.USES);
            assertThat(r.other().name()).isEqualTo("Kafka");
            assertThat(r.evidenceCount()).isGreaterThanOrEqualTo(2);
            assertThat(r.evidence()).allSatisfy(e -> assertThat(e.title()).isNotBlank());
        });
        assertThat(view.relationships()).anySatisfy(r -> {
            assertThat(r.type()).isEqualTo(Relation.OWNS);
            assertThat(r.direction()).isEqualTo("in");
            assertThat(r.other().name()).isEqualTo("Shaurya Loke");
            assertThat(r.other().detail()).isEqualTo("Senior Platform Engineer · Eng");
        });
        assertThat(view.relationships()).anySatisfy(r -> assertThat(r.other().name()).isEqualTo("Platform"));
        // Lakshmi was only cc'd in a thread: mentioned, not a worker
        assertThat(view.relationships()).filteredOn(r -> r.other().name().equals("Lakshmi Sidhu"))
                .allSatisfy(r -> assertThat(r.type()).isEqualTo(Relation.MENTIONED));
    }

    @Test
    void expertsAreRankedByEvidenceAndMentionsDontCount() {
        var result = experts.find(w.a.ref("kamala"), "Who knows Kafka?", 5);
        assertThat(result.topics()).extracting(EntityRef::name).containsExactly("Kafka");
        assertThat(result.insufficient()).isFalse();
        var top = result.experts().getFirst();
        assertThat(top.name()).isEqualTo("Shaurya Loke");
        assertThat(top.strength()).isEqualTo(Strength.STRONG);
        assertThat(top.reasons()).extracting(ExpertFinder.Reason::text)
                .anyMatch(t -> t.startsWith("Assigned 'ATLAS-12"))
                .anyMatch(t -> t.startsWith("Named as an owner in 'Project Atlas"));
        assertThat(top.reasons()).allSatisfy(r -> assertThat(r.documentId()).isNotNull());
        assertThat(names(result)).contains("Yashasvi Bala").doesNotContain("Lakshmi Sidhu", "Nina Rao");
    }

    @Test
    void weakEvidenceIsSaidToBeWeak() {
        var result = experts.find(w.a.ref("kamala"), "Who is our Kubernetes expert?", 5);
        assertThat(result.insufficient()).isTrue();
        assertThat(result.message()).isEqualTo(ExpertFinder.NOT_ENOUGH);
        assertThat(result.experts()).allSatisfy(e -> assertThat(e.strength()).isEqualTo(Strength.LIMITED));
        assertThat(names(result)).containsExactly("Ekbal Garg");
    }

    @Test
    void processingAgainChangesNothing() {
        var before = counts(w.a.id);
        processing.drain();
        assertThat(counts(w.a.id)).isEqualTo(before);
        processing.reprocess(w.a.id);
        processing.drain();
        assertThat(counts(w.a.id)).isEqualTo(before);
        assertThat(processing.status(w.a.id).documents()).containsEntry("pending", 0L).containsEntry("failed", 0L);
    }

    @Test
    void aPermissionOnlyVersionBumpNeverStopsReprocessing() {
        // a permission sync records a newer version without new text: the index has nothing to do,
        // and the graph must still be able to rebuild from the indexed passages
        w.a.share("atlas-arch", "eng", "product");
        long bumped = w.a.versions.get("atlas-arch") + 100;
        jdbc.sql("UPDATE document SET source_version = ? WHERE id = ?").params(bumped, w.a.doc("atlas-arch")).update();
        var before = counts(w.a.id);
        processing.reprocess(w.a.id);
        processing.drain();
        assertThat(processing.status(w.a.id).documents()).containsEntry("pending", 0L).containsEntry("failed", 0L);
        assertThat(counts(w.a.id)).isEqualTo(before);
        assertThat(jdbc.sql("SELECT processed_version FROM graph_document_state WHERE document_id = ?").param(w.a.doc("atlas-arch"))
                .query(Long.class).single()).isEqualTo(bumped);
    }

    @Test
    void updatesReplaceAndDeletionsRemoveTheirFacts() {
        var kamala = w.a.ref("kamala");
        // the ticket is reassigned: Shaurya's assignment evidence goes with the old version
        w.a.write("atlas-12", "ATLAS-12: Load test Kafka consumers at 5x peak", "ticket", "kamala", Map.of(
                "project", "Project Atlas", "assignee", w.a.email("yashasvi")), "Rerun the Kafka load test.", "eng");
        // the only document mentioning Kubernetes is deleted
        w.a.delete("atlas-chat");
        w.settle();
        var kafka = experts.find(kamala, "Who knows Kafka?", 5);
        var shaurya = kafka.experts().stream().filter(e -> e.name().equals("Shaurya Loke")).findFirst().orElseThrow();
        assertThat(shaurya.reasons()).extracting(ExpertFinder.Reason::text).noneMatch(t -> t.startsWith("Assigned"));
        assertThat(kafka.experts()).filteredOn(e -> e.name().equals("Yashasvi Bala")).singleElement()
                .satisfies(e -> assertThat(e.reasons()).extracting(ExpertFinder.Reason::text)
                        .anyMatch(t -> t.startsWith("Assigned 'ATLAS-12")));
        assertThat(entity(kamala, "Kubernetes", EntityType.TECHNOLOGY)).isNull();
        assertThat(jdbc.sql("SELECT count(*) FROM graph_entity WHERE tenant_id = ? AND name = 'Kubernetes'").param(w.a.id)
                .query(Long.class).single()).isZero();
    }

    @Test
    void companiesNeverShareEntitiesEvenWithTheSameNames() {
        var kamala = w.a.ref("kamala");
        var bea = w.b.ref("bea");
        UUID atlasA = entity(kamala, "Project Atlas", EntityType.PROJECT);
        UUID atlasB = entity(bea, "Project Atlas", EntityType.PROJECT);
        assertThat(atlasA).isNotNull().isNotEqualTo(atlasB);
        assertThat(graph.entity(kamala, atlasB)).isEmpty();
        assertThat(graph.entity(bea, atlasA)).isEmpty();
        assertThat(graph.related(kamala, atlasB)).isEmpty();
        // B's Shaurya worked on B's Atlas; A's Shaurya, Kafka and A's documents don't exist for B
        var whoB = experts.find(bea, "Who worked on Project Atlas?", 5);
        assertThat(whoB.experts()).singleElement().satisfies(e -> {
            assertThat(e.name()).isEqualTo("Shaurya Loke");
            assertThat(e.email()).endsWith(w.b.slug + ".test");
            assertThat(e.reasons()).allSatisfy(r -> assertThat(r.title()).isEqualTo("Project Atlas — notes"));
        });
        assertThat(entity(bea, "Kafka", EntityType.TECHNOLOGY)).isNull();
        assertThat(experts.find(bea, "Who knows Kafka?", 5).experts()).isEmpty();
    }

    @Test
    void aRestrictedProjectDoesNotExistForPeopleWhoCantReadItsDocuments() {
        var kamala = w.a.ref("kamala");
        var isha = w.a.ref("isha");
        assertThat(graph.search(kamala, "Nimbus", null, 10)).isEmpty();
        assertThat(graph.search(kamala, "Snowflake", null, 10)).isEmpty();
        var asked = experts.find(kamala, "Who worked on Project Nimbus?", 5);
        assertThat(asked.topics()).isEmpty();
        assertThat(names(asked)).doesNotContain("Isha Kapoor");
        UUID nimbus = entity(isha, "Project Nimbus", EntityType.PROJECT);
        assertThat(nimbus).isNotNull();
        assertThat(graph.entity(kamala, nimbus)).isEmpty();
        assertThat(names(experts.find(isha, "Who worked on Project Nimbus?", 5))).containsExactly("Isha Kapoor");
        // Isha is in the directory, but her profile shows nothing of Nimbus to Kamala
        UUID ishaId = entity(kamala, "Isha Kapoor", EntityType.PERSON);
        assertThat(graph.entity(kamala, ishaId).orElseThrow().relationships())
                .noneMatch(r -> r.other().name().contains("Nimbus") || r.other().name().equals("Snowflake"));
        // and nobody outside HR learns anything from the salary document
        assertThat(experts.find(kamala, "Who is receiving the highest salary?", 5).experts()).isEmpty();
    }

    @Test
    void revokingAccessToTheEvidenceHidesTheFactsAtOnce() {
        var kamala = w.a.ref("kamala");
        assertThat(names(experts.find(kamala, "Who knows Kafka?", 5))).contains("Shaurya Loke");
        for (String doc : List.of("atlas-arch", "atlas-12", "atlas-chat")) {
            w.a.share(doc, "hr");
        }
        // no reprocessing needed: visibility is decided by the documents' current permissions
        var after = experts.find(kamala, "Who knows Kafka?", 5);
        assertThat(names(after)).doesNotContain("Shaurya Loke").contains("Yashasvi Bala");
        UUID atlas = entity(kamala, "Project Atlas", EntityType.PROJECT);
        assertThat(atlas).isNull();
    }

    @Test
    void disabledPeopleAndUsersFailClosed() {
        var kamala = w.a.ref("kamala");
        users.setStatus(w.a.id, w.a.ref("shaurya").userId(), "disabled");
        assertThat(names(experts.find(kamala, "Who knows Kafka?", 5))).doesNotContain("Shaurya Loke");
        users.setStatus(w.a.id, kamala.userId(), "disabled");
        assertThat(experts.find(kamala, "Who knows Kafka?", 5).experts()).isEmpty();
        assertThat(graph.search(kamala, "Atlas", null, 10)).isEmpty();
        assertThat(graph.search(new UserRef(w.a.id, UUID.randomUUID()), "Atlas", null, 10)).isEmpty();
    }

    @Test
    void relatedProjectsComeWithTheirReasons() {
        var kamala = w.a.ref("kamala");
        UUID atlas = entity(kamala, "Project Atlas", EntityType.PROJECT);
        var related = graph.related(kamala, atlas);
        assertThat(related).first().satisfies(r -> {
            assertThat(r.entity().name()).isEqualTo("Payment Modernization");
            assertThat(r.reasons()).anyMatch(s -> s.startsWith("Both use") && s.contains("Kafka"));
            assertThat(r.reasons()).contains("Yashasvi Bala works on both");
        });
        assertThat(related).noneMatch(r -> r.entity().name().contains("Nimbus"));
    }

    @Test
    void questionsNamingAProjectGetItsEvidence() {
        var kamala = w.a.ref("kamala");
        var passages = graph.contextFor(kamala, "What technologies does Project Atlas use?", 3);
        assertThat(passages).isNotEmpty().hasSizeLessThanOrEqualTo(3);
        var atlasDocs = List.of(w.a.doc("atlas-arch"), w.a.doc("atlas-12"), w.a.doc("atlas-chat"));
        assertThat(passages).allSatisfy(p -> assertThat(atlasDocs).contains(p.documentId()));
        assertThat(graph.contextFor(kamala, "What does Project Nimbus use?", 3)).isEmpty();
    }
}
