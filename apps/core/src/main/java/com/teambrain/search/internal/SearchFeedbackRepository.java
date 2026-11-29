package com.teambrain.search.internal;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Search feedback: a keyed hash of the query (never the query itself), the result and a rating.
 * Keyed with the server's secret and the tenant, so short queries can't be recovered by hashing a
 * dictionary, and equal queries in two tenants don't match.
 */
@Repository
public class SearchFeedbackRepository {

    private final JdbcClient jdbc;
    private final byte[] key;

    SearchFeedbackRepository(JdbcClient jdbc, @Value("${teambrain.secrets.key:}") String secret) {
        if (secret == null || secret.isBlank()) {
            // with a known key the stored hashes of short queries could be reversed by guessing
            throw new IllegalStateException("TEAMBRAIN_SECRETS_KEY is not set (32 bytes, base64); see .env.example");
        }
        this.jdbc = jdbc;
        this.key = ("teambrain-search-feedback:" + secret).getBytes(StandardCharsets.UTF_8);
    }

    public void save(UUID tenantId, UUID userId, String query, UUID documentId, String rating, String reason) {
        jdbc.sql("""
                INSERT INTO search_feedback (tenant_id, user_id, query_hash, document_id, rating, reason)
                VALUES (?, ?, ?, ?, ?, ?)""")
                .params(tenantId, userId, hash(tenantId, query), documentId, rating, reason).update();
    }

    String hash(UUID tenantId, String query) {
        try {
            String normalized = query == null ? "" : query.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update((tenantId + "|").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
