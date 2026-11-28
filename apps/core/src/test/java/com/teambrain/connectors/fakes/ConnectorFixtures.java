package com.teambrain.connectors.fakes;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

// Small queries the provider tests share.
public final class ConnectorFixtures {

    private ConnectorFixtures() {
    }

    public static String state(String authorizationUrl) {
        for (String pair : URI.create(authorizationUrl).getRawQuery().split("&")) {
            if (pair.startsWith("state=")) {
                return URLDecoder.decode(pair.substring(6), StandardCharsets.UTF_8);
            }
        }
        throw new IllegalArgumentException("no state in " + authorizationUrl);
    }

    public static Map<String, Object> doc(JdbcClient jdbc, UUID tenant, String source, String externalId) {
        return jdbc.sql("""
                SELECT acl::text AS acl, permission_state, permission_note, deleted_at IS NOT NULL AS deleted,
                       source_version, title, url, metadata::text AS metadata, object_key
                FROM document WHERE tenant_id = ? AND source = ? AND external_id = ?
                """).params(tenant, source, externalId).query().singleRow();
    }

    public static long live(JdbcClient jdbc, UUID tenant, String source) {
        return jdbc.sql("SELECT count(*) FROM document WHERE tenant_id = ? AND source = ? AND deleted_at IS NULL")
                .params(tenant, source).query(Long.class).single();
    }
}
