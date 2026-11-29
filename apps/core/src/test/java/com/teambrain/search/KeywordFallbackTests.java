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
import com.teambrain.indexing.EmbeddingProvider;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.PermissionFixtures;
import com.teambrain.search.SearchService.Result;
import com.teambrain.search.SearchService.SearchRequest;
import com.teambrain.shared.ModelHttp.ModelException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The embedding model is down: search still works, by keywords, with the same permissions. */
@IntegrationTest
@Import({ConnectorTestSupport.class, KeywordFallbackTests.ModelDown.class})
class KeywordFallbackTests {

    @TestConfiguration(proxyBeanMethods = false)
    static class ModelDown {

        @Bean
        @Primary
        EmbeddingProvider unreachable() {
            return new EmbeddingProvider() {
                @Override
                public String model() {
                    return "down-v1";
                }

                @Override
                public int dimensions() {
                    return 768;
                }

                @Override
                public List<float[]> embed(List<String> texts) {
                    throw new ModelException("can't reach models.test: ConnectException", true);
                }
            };
        }
    }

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

    @Test
    void searchFallsBackToKeywordsAndSaysSo() {
        var w = new SearchWorld(new PermissionFixtures(jdbc, identityImport, sourceIdentities, users, documents), documents,
                indexing, jdbc);
        var hr = search.search(w.a.ref("hal"), new SearchRequest("payroll calendar salary", SearchFilters.none(), 0, 10));
        assertThat(hr.mode()).isEqualTo("keyword");
        assertThat(hr.results()).extracting(Result::title).contains(PAYROLL);
        assertThat(hr.results()).allSatisfy(r -> assertThat(r.matchedBy()).isEqualTo("keyword"));

        var eng = search.search(w.a.ref("ana"), new SearchRequest("payroll calendar salary", SearchFilters.none(), 0, 25));
        assertThat(eng.results()).extracting(Result::title).doesNotContain(PAYROLL);
        assertThat(search.search(w.a.ref("ana"), new SearchRequest("daily allowance travel", SearchFilters.none(), 0, 10))
                .results()).extracting(Result::title).contains(TRAVEL);
    }
}
