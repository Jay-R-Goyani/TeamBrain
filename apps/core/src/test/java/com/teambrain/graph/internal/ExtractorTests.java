package com.teambrain.graph.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.documents.graph.GraphSource.GraphDocument;
import com.teambrain.documents.graph.GraphSource.Passage;
import com.teambrain.graph.EntityType;
import com.teambrain.graph.EvidenceKind;
import com.teambrain.graph.Relation;
import com.teambrain.graph.internal.Extractor.Fact;
import com.teambrain.identity.Users.DirectoryEntry;
import com.teambrain.identity.Users.Team;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ExtractorTests {

    static final Team PLATFORM = new Team("eng-platform", "Platform");
    static final Directory DIRECTORY = new Directory(List.of(
            person("shaurya.loke@k.test", "Shaurya Loke", PLATFORM),
            person("yashasvi.bala@k.test", "Yashasvi Bala", PLATFORM),
            person("kamala.pant@k.test", "Kamala Pant", PLATFORM),
            person("lakshmi.sidhu@k.test", "Lakshmi Sidhu"),
            person("pahal.balay@k.test", "Pahal Balay"),
            person("pahal.goswami@k.test", "Pahal Goswami"),
            // two people with the same full name: neither may be resolved from the name
            person("arun.rao@k.test", "Arun Rao"),
            person("arun.rao2@k.test", "Arun Rao")));

    static DirectoryEntry person(String email, String name, Team... teams) {
        return new DirectoryEntry(UUID.randomUUID(), email, name, "active", null, List.of(teams));
    }

    static GraphDocument doc(String title, String type, Map<String, Object> metadata) {
        return new GraphDocument(UUID.randomUUID(), UUID.randomUUID(), 1, title, "kayzen", type, metadata, Instant.now());
    }

    static List<Fact> facts(GraphDocument doc, String... passages) {
        var list = new ArrayList<Passage>();
        for (int i = 0; i < passages.length; i++) {
            list.add(new Passage(i, doc.title(), passages[i]));
        }
        return new Extractor(DIRECTORY, new HashMap<>(), new HashMap<>()).extract(doc, list).facts();
    }

    static boolean has(List<Fact> facts, String source, Relation relation, String target, EvidenceKind kind) {
        return facts.stream().anyMatch(f -> f.source().name().equals(source) && f.relation() == relation
                && f.target().name().equals(target) && f.kind() == kind);
    }

    @Test
    void ownersAuthorsAndTechnologiesOfAProjectDocument() {
        var facts = facts(doc("Kafka at Kayzen", "technical_doc", Map.of("project", "Project Atlas",
                "author", "kamala.pant@k.test")), """
                Topics are keyed by order id. Consumers are Java services on Spring Boot; watch consumer lag.
                Owners
                - Kafka platform: Shaurya Loke
                - Team: Platform""");
        assertThat(has(facts, "Shaurya Loke", Relation.OWNS, "Project Atlas", EvidenceKind.OWNER)).isTrue();
        assertThat(has(facts, "Kamala Pant", Relation.WORKED_ON, "Project Atlas", EvidenceKind.AUTHORED)).isTrue();
        assertThat(has(facts, "Project Atlas", Relation.USES, "Kafka", EvidenceKind.DESCRIBED)).isTrue();
        assertThat(has(facts, "Project Atlas", Relation.USES, "Spring Boot", EvidenceKind.DESCRIBED)).isTrue();
        assertThat(has(facts, "Project Atlas", Relation.INVOLVES, "Consumer lag", EvidenceKind.DESCRIBED)).isTrue();
        assertThat(has(facts, "Project Atlas", Relation.OWNED_BY, "Platform", EvidenceKind.OWNER)).isTrue();
        // the owner's and the author's experience with what the document covers
        assertThat(has(facts, "Shaurya Loke", Relation.WORKED_WITH, "Kafka", EvidenceKind.OWNER)).isTrue();
        assertThat(has(facts, "Kamala Pant", Relation.WORKED_WITH, "Kafka", EvidenceKind.AUTHORED)).isTrue();
    }

    @Test
    void aReplacedOrSupersededTechnologyIsNotWhatTheProjectUses() {
        // the decision that replaced it: Kafka is used, RabbitMQ is what it replaced
        var decision = facts(doc("Decision record: Adopt Kafka", "decision_record", Map.of("project", "Project Atlas")), """
                ## Context
                The RabbitMQ prototype for Project Atlas could not replay events.
                ## Decision
                Adopt Kafka for asynchronous event processing in Project Atlas, replacing the RabbitMQ prototype.""");
        assertThat(has(decision, "Project Atlas", Relation.USES, "Kafka", EvidenceKind.DESCRIBED)).isTrue();
        assertThat(decision).noneMatch(f -> f.relation() == Relation.USES && f.target().name().equals("RabbitMQ"));
        // "migrated from X to Y" drops X only
        var migrated = facts(doc("Atlas notes", "technical_doc", Map.of("project", "Project Atlas")),
                "We migrated from RabbitMQ to Kafka last quarter.");
        assertThat(has(migrated, "Project Atlas", Relation.USES, "Kafka", EvidenceKind.DESCRIBED)).isTrue();
        assertThat(migrated).noneMatch(f -> f.relation() == Relation.USES && f.target().name().equals("RabbitMQ"));
        // the older draft that did plan RabbitMQ keeps its (dated) fact: a conflict is shown, not hidden
        var draft = facts(doc("Atlas design note: message broker (2024)", "technical_doc", Map.of("project", "Project Atlas")), """
                ## Status
                Draft from the first Atlas prototype. Superseded by the September 2025 decision record.
                ## Proposal
                Project Atlas will use RabbitMQ for order and inventory events.""");
        assertThat(has(draft, "Project Atlas", Relation.USES, "RabbitMQ", EvidenceKind.DESCRIBED)).isTrue();
    }

    @Test
    void speakersCountOnlyForWhatTheyThemselvesSaidAndMentionsNeverCountAsWork() {
        var facts = facts(doc("#project-atlas: consumer lag after the sale", "chat_thread", Map.of("channel", "project-atlas")),
                """
                **Shaurya Loke**: Lag is back to zero; I moved the Kafka keys to order id.
                **Yashasvi Bala**: Retries are in too. cc Lakshmi Sidhu
                Kamala Pant (2025-11-03 10:12): Let's add a Redis cache later.""");
        assertThat(has(facts, "Shaurya Loke", Relation.DISCUSSED, "Kafka", EvidenceKind.PARTICIPATED)).isTrue();
        assertThat(has(facts, "Yashasvi Bala", Relation.WORKED_ON, "Project Atlas", EvidenceKind.PARTICIPATED)).isTrue();
        // Slack's own format works the same way
        assertThat(has(facts, "Kamala Pant", Relation.DISCUSSED, "Redis", EvidenceKind.PARTICIPATED)).isTrue();
        // Yashasvi didn't talk about Kafka, Shaurya did
        assertThat(has(facts, "Yashasvi Bala", Relation.DISCUSSED, "Kafka", EvidenceKind.PARTICIPATED)).isFalse();
        // Lakshmi was only cc'd
        assertThat(facts).filteredOn(f -> f.source().name().equals("Lakshmi Sidhu"))
                .allSatisfy(f -> {
                    assertThat(f.relation()).isEqualTo(Relation.MENTIONED);
                    assertThat(f.kind()).isEqualTo(EvidenceKind.MENTIONED);
                })
                .isNotEmpty();
    }

    @Test
    void ticketsGiveAssigneeAndReporterWithTheirOwnStrength() {
        var facts = facts(doc("ATLAS-12: Load test Kafka consumers", "ticket", Map.of("project", "Project Atlas",
                "key", "ATLAS-12", "assignee", "shaurya.loke@k.test", "reporter", "kamala.pant@k.test")),
                "Run the sale-day profile at 5x against the order-events consumers.");
        assertThat(has(facts, "Shaurya Loke", Relation.WORKED_ON, "Project Atlas", EvidenceKind.ASSIGNED)).isTrue();
        assertThat(has(facts, "Kamala Pant", Relation.WORKED_ON, "Project Atlas", EvidenceKind.REPORTED)).isTrue();
        assertThat(has(facts, "Shaurya Loke", Relation.WORKED_WITH, "Kafka", EvidenceKind.ASSIGNED)).isTrue();
        // "Load test" in the title
        assertThat(has(facts, "Project Atlas", Relation.INVOLVES, "Load testing", EvidenceKind.DESCRIBED)).isTrue();
    }

    @Test
    void decisionsHaveTheirMakersAndTheProjectTheyAffect() {
        var facts = facts(doc("Decision record: Adopt Kafka", "technical_doc", Map.of("project", "Project Atlas")), """
                Decision
                Adopt Kafka for asynchronous event processing in Project Atlas, replacing the RabbitMQ prototype.
                Decided by: Kamala Pant and Shaurya Loke""");
        String decision = "Adopt Kafka for asynchronous event processing in Project Atlas, replacing the RabbitMQ prototype.";
        assertThat(has(facts, decision, Relation.AFFECTS, "Project Atlas", EvidenceKind.DESCRIBED)).isTrue();
        assertThat(has(facts, "Kamala Pant", Relation.MADE, decision, EvidenceKind.DECIDED)).isTrue();
        assertThat(has(facts, "Shaurya Loke", Relation.MADE, decision, EvidenceKind.DECIDED)).isTrue();
        // the decision replaces RabbitMQ: it's evidence for Kafka, not for RabbitMQ
        assertThat(has(facts, "Project Atlas", Relation.USES, "Kafka", EvidenceKind.DESCRIBED)).isTrue();
        assertThat(has(facts, "Project Atlas", Relation.USES, "RabbitMQ", EvidenceKind.DESCRIBED)).isFalse();
    }

    @Test
    void firstNamesAndSharedNamesStayUnresolved() {
        var doc = doc("#project-atlas: cache", "chat_thread", Map.of("channel", "project-atlas"));
        var passages = List.of(new Passage(0, null, """
                **Shaurya Loke**: Pahal said the cache TTL is five minutes. Arun Rao agreed."""));
        var result = new Extractor(DIRECTORY, new HashMap<>(), new HashMap<>()).extract(doc, passages);
        assertThat(result.facts()).noneMatch(f -> f.source().name().startsWith("Pahal") || f.source().name().equals("Arun Rao"));
        assertThat(result.unresolved()).isEqualTo(2);
        assertThat(DIRECTORY.resolve("Pahal")).isEmpty();
        assertThat(DIRECTORY.resolve("Arun Rao")).isEmpty();
        assertThat(DIRECTORY.resolve("@pahal.balay")).get().satisfies(p -> assertThat(p.entry().displayName())
                .isEqualTo("Pahal Balay"));
    }

    @Test
    void aBareTicketKeyIsNeverMadeIntoAProject() {
        var facts = facts(doc("MOB-142: Move app login to the new auth service", "ticket", Map.of("project", "MOB",
                "assignee", "shaurya.loke@k.test")), "Blocked on the security review.");
        assertThat(facts).noneMatch(f -> f.target().type() == EntityType.PROJECT);
        // a key the tenant already knows does resolve
        var known = new LinkedHashMap<String, String>(Map.of("atlas", "Project Atlas"));
        var resolved = new Extractor(DIRECTORY, known, new HashMap<>()).extract(doc("ATLAS-9", "ticket",
                Map.of("project", "ATLAS", "assignee", "shaurya.loke@k.test")), List.of(new Passage(0, null, "Fix it.")));
        assertThat(resolved.facts()).anyMatch(f -> f.target().name().equals("Project Atlas"));
    }

    @Test
    void vocabularyMatchesAliasesButNotOrdinaryWords() {
        assertThat(Vocabulary.find("We run it on k8s with Postgres and a cache.")).extracting(m -> m.term().name())
                .containsExactly("Kubernetes", "PostgreSQL", "Caching");
        assertThat(Vocabulary.find("How do users react to the spark of a new idea? Let's go.")).isEmpty();
        assertThat(Vocabulary.find("JavaScript is not Java")).extracting(m -> m.term().name()).containsExactly("Java");
    }

    @Test
    void incidentsHaveTheirResolversWhatTheyAffectAndOneNameAcrossDocuments() {
        var rca = doc("Checkout API outage — RCA", "technical_doc", Map.of("project", "Payment Modernization",
                "service", "Checkout API", "incident", "2025-12-05 checkout outage", "author", "shaurya.loke@k.test"));
        var facts = facts(rca, """
                ## Root cause
                A configuration change flushed the Redis price cache.
                ## Fix
                - Fix implemented by Yashasvi Bala.
                ## Owners
                - Incident lead: Shaurya Loke
                ## Thanks
                Thanks to Lakshmi Sidhu for spotting it.""");
        String name = "Checkout outage (2025-12-05)";
        assertThat(has(facts, "Shaurya Loke", Relation.RESOLVED, name, EvidenceKind.OWNER)).isTrue();
        assertThat(has(facts, "Yashasvi Bala", Relation.RESOLVED, name, EvidenceKind.ASSIGNED)).isTrue();
        assertThat(has(facts, name, Relation.AFFECTS, "Checkout API", EvidenceKind.DESCRIBED)).isTrue();
        assertThat(has(facts, name, Relation.AFFECTS, "Payment Modernization", EvidenceKind.DESCRIBED)).isTrue();
        assertThat(has(facts, name, Relation.INVOLVES, "Redis", EvidenceKind.DESCRIBED)).isTrue();
        assertThat(has(facts, "Yashasvi Bala", Relation.WORKED_WITH, "Redis", EvidenceKind.ASSIGNED)).isTrue();
        // only thanked: mentioned, never a resolver
        assertThat(has(facts, "Lakshmi Sidhu", Relation.MENTIONED, name, EvidenceKind.MENTIONED)).isTrue();
        assertThat(facts.stream().filter(f -> f.source().name().equals("Lakshmi Sidhu"))
                .noneMatch(f -> f.relation() == Relation.RESOLVED || f.relation() == Relation.WORKED_ON)).isTrue();
        // the thread about the same incident shares the entity (same label, same key, same name)
        var thread = facts(doc("#payments-modernization: checkout outage", "chat_thread", Map.of("channel", "payments-modernization",
                "project", "Payment Modernization", "incident", "2025-12-05 checkout outage")),
                "**Shaurya Loke**: Checkout is back; the Redis cache was flushed.");
        assertThat(has(thread, "Shaurya Loke", Relation.WORKED_ON, name, EvidenceKind.PARTICIPATED)).isTrue();
        assertThat(thread.stream().filter(f -> f.target().type() == EntityType.INCIDENT).map(f -> f.target().key()).distinct())
                .containsExactly("2025 12 05 checkout outage");
        // a title alone makes an RCA an incident; a chat title alone doesn't
        assertThat(facts(doc("Search outage postmortem", "technical_doc", Map.of("service", "Search API")), "Owner: Kamala Pant"))
                .anyMatch(f -> f.target().type() == EntityType.INCIDENT && f.target().name().equals("Search outage postmortem"));
        assertThat(facts(doc("#ops: outage chatter", "chat_thread", Map.of("channel", "ops")), "**Kamala Pant**: all good now"))
                .noneMatch(f -> f.target().type() == EntityType.INCIDENT);
    }

    @Test
    void relationshipsOnlyConnectTheirKindsOfEntity() {
        assertThat(Relation.USES.allows(EntityType.PROJECT, EntityType.TECHNOLOGY)).isTrue();
        assertThatThrownBy(() -> Relation.USES.check(EntityType.PERSON, EntityType.TECHNOLOGY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Keys.project("Project Atlas")).isEqualTo(Keys.project("#project-atlas")).isEqualTo(Keys.project("atlas"));
    }
}
