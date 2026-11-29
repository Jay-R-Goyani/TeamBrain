package com.teambrain.indexing;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.DocumentWrite;
import com.teambrain.documents.Documents;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.permissions.Acl;
import com.teambrain.shared.ModelHttp.ModelException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

/** A chunk the provider refuses must not stop the chunks queued after it from being embedded. */
@IntegrationTest
@Import({ConnectorTestSupport.class, EmbeddingRejectionTests.PickyProvider.class})
class EmbeddingRejectionTests {

    @TestConfiguration(proxyBeanMethods = false)
    static class PickyProvider {

        @Bean
        @Primary
        EmbeddingProvider picky() {
            return new EmbeddingProvider() {
                @Override
                public String model() {
                    return "picky-v1";
                }

                @Override
                public int dimensions() {
                    return 768;
                }

                @Override
                public List<float[]> embed(List<String> texts) {
                    var out = new ArrayList<float[]>();
                    for (String t : texts) {
                        if (t.contains("UNEMBEDDABLE")) {
                            throw new ModelException("provider answered HTTP 400", false);
                        }
                        var v = new float[768];
                        v[Math.floorMod(t.hashCode(), 768)] = 1;
                        out.add(v);
                    }
                    return out;
                }
            };
        }
    }

    @Autowired
    Documents documents;
    @Autowired
    IndexingService indexing;
    @Autowired
    Tenants tenants;
    @Autowired
    JdbcClient jdbc;

    @Test
    void aRejectedChunkIsSetAsideAndTheRestAreEmbedded() {
        Tenant tenant = ConnectorTestSupport.newTenant(tenants);
        write(tenant, "bad", "This chunk is UNEMBEDDABLE by the provider.");
        for (int i = 0; i < 5; i++) {
            write(tenant, "ok-" + i, "Ordinary text number " + i + ".");
        }
        indexing.drain();
        var status = indexing.status(tenant.id());
        assertThat(status.chunks()).isEqualTo(6);
        assertThat(status.embeddedChunks()).isEqualTo(5);
        assertThat(status.unembeddableChunks()).isEqualTo(1);
        // set aside, not retried every round
        assertThat(indexing.embedOnce()).isZero();
    }

    private void write(Tenant tenant, String id, String text) {
        documents.upsert(new DocumentWrite(tenant.id(), tenant.slug(), null, "test", id, 1, "Doc " + id,
                "https://x.test/" + id, "page", Instant.now(), Map.of(), Acl.tenantWide(tenant.slug()),
                text.getBytes(StandardCharsets.UTF_8), "text/markdown"));
        Awaitility.await().until(() -> jdbc.sql("""
                SELECT count(*) FROM document_index i JOIN document d ON d.id = i.document_id
                WHERE d.tenant_id = ? AND d.external_id = ?""").params(tenant.id(), id).query(Long.class).single() == 1);
    }
}
