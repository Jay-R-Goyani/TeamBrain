package com.teambrain.search;

import static com.teambrain.search.SearchWorld.PAYROLL;
import static com.teambrain.search.SearchWorld.TRAVEL;
import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.Documents;
import com.teambrain.documents.SearchFilters;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.Users;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.PermissionFixtures;
import com.teambrain.permissions.UserRef;
import com.teambrain.search.SearchService.Result;
import com.teambrain.search.SearchService.SearchRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Search returns only what the caller may read: results, snippets, titles, suggestions, filters, previews. */
@IntegrationTest
@Import(ConnectorTestSupport.class)
class SearchTests {

    @Autowired
    SearchService search;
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

    List<Result> find(UserRef user, String q) {
        return search.search(user, new SearchRequest(q, SearchFilters.none(), 0, 25)).results();
    }

    List<String> titles(UserRef user, String q) {
        return find(user, q).stream().map(Result::title).toList();
    }

    @Test
    void keywordSearchFindsReadableDocumentsWithHighlightedSnippets() {
        var results = find(w.a.ref("ana"), "daily allowance domestic travel");
        assertThat(results).isNotEmpty();
        var top = results.getFirst();
        assertThat(top.title()).isEqualTo(TRAVEL);
        assertThat(top.url()).isEqualTo("https://src.test/confluence/travel");
        assertThat(top.author()).isEqualTo("meera");
        assertThat(top.snippet()).anySatisfy(s -> assertThat(s.match()).isTrue());
        assertThat(String.join("", top.snippet().stream().map(SearchService.Segment::text).toList())).contains("3000 INR");
    }

    @Test
    void restrictedDocumentsNeverAppearForOthersNotEvenAsTitlesOrSnippets() {
        assertThat(titles(w.a.ref("hal"), "salary credited")).contains(PAYROLL);
        for (String user : List.of("ana", "raj")) {
            var results = find(w.a.ref(user), "salary credited bonus pool");
            assertThat(results).extracting(Result::title).doesNotContain(PAYROLL);
            assertThat(results).allSatisfy(r -> assertThat(r.snippet().toString()).doesNotContain("bonus pool"));
        }
        assertThat(titles(w.a.ref("ana"), "deployments tuesdays")).contains("Deploy runbook");
        assertThat(titles(w.a.ref("hal"), "deployments tuesdays")).doesNotContain("Deploy runbook");
    }

    @Test
    void privateChannelThreadsReachOnlyChannelMembers() {
        assertThat(titles(w.a.ref("raj"), "board expansion Pune")).contains("#exec: board numbers");
        assertThat(titles(w.a.ref("ana"), "board expansion Pune")).doesNotContain("#exec: board numbers");
        assertThat(titles(w.a.ref("hal"), "board expansion Pune")).doesNotContain("#exec: board numbers");
    }

    @Test
    void otherTenantsDeletedAndQuarantinedDocumentsAreInvisible() {
        assertThat(find(w.a.ref("hal"), "zebracorn")).isEmpty();                 // only tenant B has this word
        assertThat(titles(w.b.ref("bea"), "zebracorn bonus")).containsExactly(PAYROLL);
        assertThat(titles(w.b.ref("bea"), "confidential last working day")).isEmpty();   // only in tenant A
        assertThat(titles(w.a.ref("ana"), "allowance used to be 1500")).doesNotContain("Old travel policy");
        assertThat(titles(w.a.ref("ana"), "travel budget crore")).doesNotContain("Travel budget sheet");
        // the same user id under the other tenant is nobody
        assertThat(find(new UserRef(w.b.id, w.a.ref("hal").userId()), "salary")).isEmpty();
    }

    @Test
    void revokingAccessRemovesResultsPreviewsAndSuggestionsImmediately() {
        UUID travel = w.doc(w.a, "travel");
        assertThat(titles(w.a.ref("ana"), "hotels reimbursed")).contains(TRAVEL);
        assertThat(search.preview(w.a.ref("ana"), travel, null, null)).isPresent();
        w.setAcl(w.a, "travel", w.a.g("hr"));
        assertThat(titles(w.a.ref("ana"), "hotels reimbursed")).doesNotContain(TRAVEL);
        assertThat(search.preview(w.a.ref("ana"), travel, null, null)).isEmpty();
        assertThat(search.suggest(w.a.ref("ana"), "Domestic", 8)).doesNotContain(TRAVEL);
        assertThat(search.evidence(w.a.ref("ana"), "hotel reimbursement", 8, 2))
                .noneSatisfy(e -> assertThat(e.documentId()).isEqualTo(travel));
        assertThat(titles(w.a.ref("hal"), "hotels reimbursed")).contains(TRAVEL);
    }

    @Test
    void previewIsCheckedOnEveryCallAndLooksTheSameForMissingAndForbidden() {
        UUID payroll = w.doc(w.a, "payroll");
        var preview = search.preview(w.a.ref("hal"), payroll, 0, "salary");
        assertThat(preview).isPresent();
        assertThat(preview.get().passages()).isNotEmpty();
        assertThat(preview.get().passages().getFirst().text()).contains("Salary is credited");
        assertThat(preview.get().passages().getFirst().highlight()).anySatisfy(s -> assertThat(s.match()).isTrue());
        assertThat(search.preview(w.a.ref("ana"), payroll, 0, null)).isEmpty();
        assertThat(search.preview(w.a.ref("ana"), UUID.randomUUID(), 0, null)).isEmpty();
        assertThat(search.preview(w.b.ref("bea"), payroll, 0, null)).isEmpty();
    }

    @Test
    void suggestionsAndFiltersOnlyReflectReadableDocuments() {
        assertThat(search.suggest(w.a.ref("hal"), "Pay", 8)).containsExactly(PAYROLL);
        assertThat(search.suggest(w.a.ref("ana"), "Pay", 8)).isEmpty();
        assertThat(search.suggest(w.a.ref("ana"), "d", 8)).isEmpty();      // too short
        var anaFacets = search.filters(w.a.ref("ana"));
        assertThat(anaFacets.sources()).contains("confluence").doesNotContain("gdrive");
        assertThat(anaFacets.authors()).doesNotContain("hal");
        assertThat(search.filters(w.a.ref("hal")).sources()).contains("gdrive");
    }

    @Test
    void filtersRestrictResults() {
        var hal = w.a.ref("hal");
        var all = search.search(hal, new SearchRequest("travel allowance", SearchFilters.none(), 0, 25)).results();
        assertThat(all).extracting(Result::source).contains("confluence", "slack");
        var onlySlack = search.search(hal, new SearchRequest("travel allowance",
                new SearchFilters(List.of("slack"), null, null, null, null), 0, 25)).results();
        assertThat(onlySlack).isNotEmpty().allSatisfy(r -> assertThat(r.source()).isEqualTo("slack"));
        var byAuthor = search.search(hal, new SearchRequest("travel allowance",
                new SearchFilters(null, null, null, null, "MEERA"), 0, 25)).results();
        assertThat(byAuthor).extracting(Result::title).containsExactly(TRAVEL);
        var future = search.search(hal, new SearchRequest("travel allowance",
                new SearchFilters(null, null, Instant.now().plus(Duration.ofDays(1)), null, null), 0, 25)).results();
        assertThat(future).isEmpty();
    }

    @Test
    void hybridResultsAreOnePerDocumentAndPagesDontRepeat() {
        // a long document with many matching chunks still appears once
        var text = new StringBuilder("# Expenses\n\n");
        for (int i = 0; i < 40; i++) {
            text.append("Expense claims for travel are filed in the expense tool within thirty days. ");
        }
        w.write(w.a, "expenses", "Expense handbook", "confluence", "page", "meera", text.toString(), w.a.all());
        w.write(w.a, "expenses-2", "Expense FAQ", "confluence", "page", "meera", "Expense claims need receipts.", w.a.all());
        w.indexAll();
        var hal = w.a.ref("hal");
        var page0 = search.search(hal, new SearchRequest("expense claims", SearchFilters.none(), 0, 1));
        var page1 = search.search(hal, new SearchRequest("expense claims", SearchFilters.none(), 1, 1));
        assertThat(page0.mode()).isEqualTo("hybrid");
        assertThat(page0.hasMore()).isTrue();
        assertThat(page0.results()).hasSize(1);
        assertThat(page1.results()).hasSize(1);
        assertThat(page0.results().getFirst().documentId()).isNotEqualTo(page1.results().getFirst().documentId());
        var everything = search.search(hal, new SearchRequest("expense claims", SearchFilters.none(), 0, 25)).results();
        assertThat(new HashSet<>(everything.stream().map(Result::documentId).toList())).hasSize(everything.size());
        assertThat(everything).anySatisfy(r -> assertThat(r.matchedBy()).isIn("both", "semantic"));
    }

    @Test
    void synonymsExpandKeywordQueries() {
        w.write(w.a, "leave", "Leave policy", "confluence", "page", "meera",
                "Every employee gets 24 days of leave per year.", w.a.all());
        w.indexAll();
        assertThat(titles(w.a.ref("ana"), "pto days")).contains("Leave policy");
    }

    @Test
    void staleDocumentsThatCantBeVerifiedAreDroppedByTheLateCheck() {
        UUID deploys = w.doc(w.a, "deploys");
        jdbc.sql("UPDATE document SET acl_observed_at = now() - interval '1 hour' WHERE id = ?").param(deploys).update();
        assertThat(titles(w.a.ref("ana"), "deployments tuesdays")).doesNotContain("Deploy runbook");
    }

    @Test
    void staleUnverifiableDocumentsAreNotSuggestedOrCountedInFilters() {
        UUID payroll = w.doc(w.a, "payroll");
        assertThat(search.suggest(w.a.ref("hal"), "Payroll", 8)).contains(SearchWorld.PAYROLL);
        assertThat(search.filters(w.a.ref("hal")).sources()).contains("gdrive");
        jdbc.sql("UPDATE document SET acl_observed_at = now() - interval '1 hour' WHERE id = ?").param(payroll).update();
        assertThat(search.suggest(w.a.ref("hal"), "Payroll", 8)).doesNotContain(SearchWorld.PAYROLL);
        assertThat(search.filters(w.a.ref("hal")).sources()).doesNotContain("gdrive");
    }

    @Test
    void continuingFromNextOffsetNeverRepeatsAResultWhenTheLateCheckSkipsOne() {
        for (int i = 0; i < 4; i++) {
            w.write(w.a, "kb-" + i, "Knowledge base " + i, "confluence", "page", "meera",
                    "Expense reports for team offsites are filed in the finance tool, case " + i + ".", w.a.all());
        }
        w.indexAll();
        var hal = w.a.ref("hal");
        var all = search.search(hal, new SearchRequest("expense reports offsites", SearchFilters.none(), 0, 25)).results();
        assertThat(all.size()).isGreaterThanOrEqualTo(4);
        // the second-ranked document can no longer be verified: page 0 skips it
        UUID skipped = all.get(1).documentId();
        jdbc.sql("UPDATE document SET acl_observed_at = now() - interval '1 hour' WHERE id = ?").param(skipped).update();
        var page0 = search.search(hal, new SearchRequest("expense reports offsites", SearchFilters.none(), 0, 2));
        var page1 = search.search(hal, new SearchRequest("expense reports offsites", SearchFilters.none(), 1, 2,
                page0.nextOffset()));
        var ids = new HashSet<UUID>();
        page0.results().forEach(r -> assertThat(ids.add(r.documentId())).isTrue());
        page1.results().forEach(r -> assertThat(ids.add(r.documentId())).as("repeated on page 2").isTrue());
        assertThat(ids).doesNotContain(skipped);
    }

    @Test
    void onlyHttpLinksReachTheClient() {
        w.write(w.a, "js-link", "Sneaky link page", "confluence", "page", "meera", "Sneaky link content here.", w.a.all());
        w.indexAll();
        jdbc.sql("UPDATE document SET url = 'javascript:alert(1)' WHERE tenant_id = ? AND external_id = 'js-link'")
                .param(w.a.id).update();
        assertThat(find(w.a.ref("ana"), "sneaky link content")).filteredOn(r -> r.title().equals("Sneaky link page"))
                .singleElement().satisfies(r -> assertThat(r.url()).isNull());
    }

    @Test
    void misspelledWordsAreAlsoSearchedAsTheClosestWordInTheCompanysDocuments() {
        // a dropped letter, a missing one, and two swapped letters ("allowacne")
        var r = search.search(w.a.ref("ana"), new SearchRequest("domestc travl allowacne", SearchFilters.none(), 0, 10));
        assertThat(r.results()).extracting(Result::title).contains(TRAVEL);
        // what the reader typed is what they see
        assertThat(r.query()).isEqualTo("domestc travl allowacne");
        // a correction towards a word that only an unreadable document contains finds nothing of it
        assertThat(titles(w.a.ref("ana"), "payrol bonuss pool")).doesNotContain(PAYROLL);
        assertThat(titles(w.a.ref("hal"), "payrol bonuss pool")).contains(PAYROLL);
    }

    @Test
    void askingForTheLatestPutsTheNewerOfTwoEquallyGoodMatchesFirst() {
        for (String week : List.of("w1", "w2")) {
            w.write(w.a, "status-" + week, "Status " + week, "slack", "slack_thread", "ana",
                    "Weekly status: the warehouse robots project is on track and the pilot continues.", w.a.all());
        }
        w.indexAll();
        jdbc.sql("UPDATE document SET source_updated_at = now() - interval '60 days' WHERE tenant_id = ? AND external_id = 'status-w2'")
                .param(w.a.id).update();
        jdbc.sql("UPDATE document SET source_updated_at = now() - interval '1 day' WHERE tenant_id = ? AND external_id = 'status-w1'")
                .param(w.a.id).update();
        assertThat(titles(w.a.ref("ana"), "latest warehouse robots status").getFirst()).isEqualTo("Status w1");
        jdbc.sql("UPDATE document SET source_updated_at = now() - interval '1 day' WHERE tenant_id = ? AND external_id = 'status-w2'")
                .param(w.a.id).update();
        jdbc.sql("UPDATE document SET source_updated_at = now() - interval '60 days' WHERE tenant_id = ? AND external_id = 'status-w1'")
                .param(w.a.id).update();
        assertThat(titles(w.a.ref("ana"), "latest warehouse robots status").getFirst()).isEqualTo("Status w2");
    }

    @Test
    void emptyAndOversizedQueriesAreHandled() {
        assertThat(find(w.a.ref("ana"), "   ")).isEmpty();
        assertThat(find(w.a.ref("ana"), "travel ".repeat(200))).isNotNull();
        assertThat(find(w.a.ref("ana"), "\"daily allowance\" -hotels")).extracting(Result::title).contains(TRAVEL);
    }
}
