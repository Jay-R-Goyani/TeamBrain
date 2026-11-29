package com.teambrain.graph;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.graph.ExpertFinder.Expert;
import com.teambrain.graph.KnowledgeGraph.RelationshipView;
import com.teambrain.identity.IdentityImport;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.UserRef;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The graph and the Expert Finder against the Kayzen generator's own M5 ground truth
 * (graph_truth.json, written in Python from the dataset's story, sharing nothing with this code). The
 * whole dataset goes through the production import, the Kayzen connector, indexing and extraction.
 */
@IntegrationTest
@Import(ConnectorTestSupport.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KayzenGraphTruthTests {

    @Autowired
    IdentityImport identity;
    @Autowired
    ConnectorService connectors;
    @Autowired
    IndexingService indexing;
    @Autowired
    GraphProcessing processing;
    @Autowired
    KnowledgeGraph graph;
    @Autowired
    ExpertFinder experts;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    JsonMapper json;

    JsonNode truth;
    UUID tenant;
    final Map<String, UUID> userIds = new HashMap<>();
    final Map<String, String> names = new HashMap<>();
    final Map<String, UUID> documents = new HashMap<>();

    @BeforeAll
    void load() throws IOException {
        Path dir = KayzenData.dir();
        if (!Files.isRegularFile(dir.resolve("graph_truth.json"))) {
            assertThat(System.getenv("TB_REQUIRE_KAYZEN_DATA")).as("Kayzen dataset missing at " + dir).isNull();
            Assumptions.abort("no Kayzen dataset with M5 content at " + dir + "; run `make kayzen-generate` first");
        }
        truth = json.readTree(dir.resolve("graph_truth.json").toFile());
        var data = new KayzenData(dir, "kayzen-graph", identity, connectors, json);
        tenant = data.tenant;
        userIds.putAll(data.userIds);
        names.putAll(data.names);
        jdbc.sql("SELECT external_id, id FROM document WHERE tenant_id = ?").param(tenant)
                .query(rs -> {
                    documents.put(rs.getString(1), rs.getObject(2, UUID.class));
                });
        indexing.enqueueMissing();
        indexing.drain();
        processing.drain();
    }

    UserRef user(String email) {
        return new UserRef(tenant, userIds.get(email));
    }

    // an engineer outside leadership, and someone in leadership
    UserRef engineer() {
        return user("ekbal.garg@kayzen.tech");
    }

    List<String> emails(ExpertFinder.Result result) {
        return result.experts().stream().map(Expert::email).toList();
    }

    @Test
    void theRightPeopleRankFirstForEachTechnology() {
        truth.get("experts").properties().forEach(entry -> {
            String topic = entry.getKey();
            JsonNode expected = entry.getValue();
            var result = experts.find(engineer(), "Who knows " + topic + "?", 10);
            var found = emails(result);
            if (expected.path("strong").isEmpty() && expected.path("good").isEmpty()) {
                // only a passing mention in a project thread: say so, and name no one as an expert
                assertThat(result.insufficient()).as(topic + " insufficient").isTrue();
                assertThat(result.experts()).as(topic).allSatisfy(e -> assertThat(e.strength()).isEqualTo(Strength.LIMITED));
                return;
            }
            if (expected.path("strong").isEmpty()) {
                assertThat(result.insufficient()).as(topic).isFalse();
                assertThat(result.experts()).as(topic + " none strong").noneMatch(e -> e.strength() == Strength.STRONG);
                var good = new ArrayList<String>();
                expected.get("good").forEach(n -> good.add(n.asString()));
                assertThat(good).as(topic + " first").contains(found.getFirst());
                return;
            }
            assertThat(result.insufficient()).as(topic).isFalse();
            var strong = new ArrayList<String>();
            expected.get("strong").forEach(n -> strong.add(n.asString()));
            assertThat(strong).as(topic + " first").contains(found.getFirst());
            for (String email : strong) {
                assertThat(result.experts()).as(topic + " " + email).filteredOn(e -> e.email().equals(email)).singleElement()
                        .satisfies(e -> assertThat(e.strength()).isEqualTo(Strength.STRONG));
            }
            expected.path("good").forEach(n -> assertThat(found).as(topic + " good").contains(n.asString()));
            expected.path("not_experts").forEach(n -> assertThat(found).as(topic + " not expert").doesNotContain(n.asString()));
        });
    }

    @Test
    void aNamedServicesOwnerComesFirstNotThePeopleOfABroaderTopic() {
        // "Checkout" also matches the Payments topic; the question is about the service
        truth.get("services").properties().forEach(entry -> {
            var result = experts.find(engineer(), "Who owns the " + entry.getKey() + "?", 10);
            assertThat(result.topics()).as(entry.getKey()).extracting(t -> t.type()).doesNotContain(EntityType.TOPIC);
            assertThat(emails(result).getFirst()).as(entry.getKey()).isEqualTo(entry.getValue().get("owner").asString());
        });
    }

    @Test
    void aQuestionAboutATeamBringsInWhatThatTeamWorksOn() {
        var passages = graph.contextFor(engineer(), "What is the platform team working on?", 6);
        var titles = jdbc.sql("SELECT title FROM document WHERE id IN (:ids)")
                .param("ids", passages.stream().map(p -> p.documentId()).toList()).query(String.class).list();
        assertThat(titles).anyMatch(t -> t.contains("Atlas"));
        // "product priorities" isn't a team question
        assertThat(graph.contextFor(engineer(), "What are our product priorities?", 6)).isEmpty();
    }

    @Test
    void projectsHaveTheirOwnersContributorsAndTechnologies() {
        truth.get("projects").properties().forEach(entry -> {
            String project = entry.getKey();
            JsonNode expected = entry.getValue();
            var reader = expected.get("visible_to").get("groups").toString().contains("leadership")
                    ? user("aarush.nath@kayzen.tech") : engineer();
            var id = graph.search(reader, project, EntityType.PROJECT, 3).stream().filter(e -> e.name().equals(project))
                    .findFirst().orElseThrow(() -> new AssertionError(project + " not found")).id();
            var view = graph.entity(reader, id).orElseThrow();
            assertThat(people(view.relationships(), Relation.OWNS)).as(project + " owner")
                    .contains(names.get(expected.get("owner").asString()));
            var workers = people(view.relationships(), Relation.OWNS);
            workers.addAll(people(view.relationships(), Relation.WORKED_ON));
            expected.get("contributors").forEach(c -> assertThat(workers).as(project + " contributor").contains(names.get(c.asString())));
            expected.path("not_contributors").forEach(c -> assertThat(workers).as(project).doesNotContain(names.get(c.asString())));
            var uses = view.relationships().stream().filter(r -> r.type() == Relation.USES).map(r -> r.other().name()).toList();
            expected.get("technologies").forEach(t -> assertThat(uses).as(project + " uses").contains(t.asString()));
            expected.path("mentioned_not_used").forEach(t -> assertThat(uses).as(project).doesNotContain(t.asString()));
        });
    }

    @Test
    void relatedProjectsAndTheDecisionAreFound() {
        var atlas = graph.search(engineer(), "Project Atlas", EntityType.PROJECT, 1).getFirst().id();
        var related = graph.related(engineer(), atlas).stream().map(r -> r.entity().name()).toList();
        truth.get("related_projects").get("Project Atlas")
                .forEach(r -> assertThat(related).contains(r.get("project").asString()));
        var decision = truth.get("decisions").get(0);
        var made = graph.entity(engineer(), atlas).orElseThrow().relationships().stream()
                .filter(r -> r.type() == Relation.AFFECTS && r.other().type() == EntityType.DECISION).map(r -> r.other().id()).findFirst()
                .orElseThrow();
        var view = graph.entity(engineer(), made).orElseThrow();
        assertThat(view.name()).isEqualTo(decision.get("text").asString());
        decision.get("made_by").forEach(p -> assertThat(people(view.relationships(), Relation.MADE)).contains(names.get(p.asString())));
    }

    @Test
    void anOutdatedTechnologyStaysVisibleWithItsOlderDate() {
        var conflict = truth.get("conflicts").get(0);
        var atlas = graph.search(engineer(), "Project Atlas", EntityType.PROJECT, 1).getFirst().id();
        var uses = graph.entity(engineer(), atlas).orElseThrow().relationships().stream()
                .filter(r -> r.type() == Relation.USES).toList();
        var old = uses.stream().filter(r -> r.other().name().equals(conflict.get("outdated").get("technology").asString()))
                .findFirst().orElseThrow();
        var current = uses.stream().filter(r -> r.other().name().equals(conflict.get("current").get("technology").asString()))
                .findFirst().orElseThrow();
        var newestOld = old.evidence().stream().map(e -> e.updatedAt()).max(Comparator.naturalOrder()).orElseThrow();
        var newestCurrent = current.evidence().stream().map(e -> e.updatedAt()).max(Comparator.naturalOrder())
                .orElseThrow();
        assertThat(newestOld).isBefore(newestCurrent);
    }

    @Test
    void aFirstNameSharedByTwoPeopleIsNeverAttachedToEither() {
        var mention = truth.get("ambiguous_mentions").get(0);
        UUID doc = documents.get(mention.get("document").asString());
        assertThat(jdbc.sql("SELECT unresolved FROM graph_document_state WHERE document_id = ?").param(doc)
                .query(Integer.class).single()).isPositive();
        for (JsonNode candidate : mention.get("candidates")) {
            assertThat(jdbc.sql("""
                    SELECT count(*) FROM graph_evidence v JOIN graph_edge e ON e.id = v.edge_id
                    JOIN graph_entity p ON p.id = e.source_id
                    WHERE v.document_id = ? AND p.key = ?""").params(doc, candidate.asString()).query(Long.class).single())
                    .as(candidate.asString()).isZero();
        }
    }

    @Test
    void theRestrictedProjectExistsOnlyForItsReaders() {
        var restricted = truth.get("restricted");
        String project = restricted.get("project").asString();
        assertThat(graph.search(engineer(), project, null, 10)).isEmpty();
        var asked = experts.find(engineer(), "Who worked on " + project + "?", 10);
        assertThat(asked.topics()).isEmpty();
        // the same answer as for a project that doesn't exist: nobody
        assertThat(asked.experts()).isEmpty();
        assertThat(experts.find(engineer(), "Who worked on Project Zebra?", 10).experts()).isEmpty();
        var hidden = new ArrayList<UUID>();
        restricted.get("objects").forEach(o -> hidden.add(documents.get(o.asString())));
        assertThat(asked.experts()).allSatisfy(e -> assertThat(e.reasons()).noneMatch(r -> hidden.contains(r.documentId())));
        var reader = user(restricted.get("readers").get(0).asString());
        assertThat(graph.search(reader, project, EntityType.PROJECT, 3)).extracting(KnowledgeGraph.EntityRef::name)
                .contains(project);
    }

    private List<String> people(List<RelationshipView> relationships, Relation type) {
        return new ArrayList<>(relationships.stream().filter(r -> r.type() == type && r.other().type() == EntityType.PERSON)
                .map(r -> r.other().name()).toList());
    }
}
