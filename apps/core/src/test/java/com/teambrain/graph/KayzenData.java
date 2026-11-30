package com.teambrain.graph;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.CreateConnector;
import com.teambrain.connectors.SyncResult;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.IdentitySnapshot;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The generated Kayzen dataset loaded into a fresh tenant through the production import and connector. */
public final class KayzenData {

    public final UUID tenant;
    public final String slug;
    public final Map<String, UUID> userIds = new HashMap<>();
    public final Map<String, String> names = new HashMap<>();

    public static Path dir() {
        String env = System.getenv("KAYZEN_DATA_DIR");
        return Path.of(env != null ? env : "../../kayzen/generated/kayzen-technology").toAbsolutePath().normalize();
    }

    public KayzenData(Path dir, String prefix, IdentityImport identity, ConnectorService connectors, JsonMapper json)
            throws IOException {
        slug = prefix + "-" + UUID.randomUUID().toString().substring(0, 6);
        var users = new ArrayList<IdentitySnapshot.User>();
        for (JsonNode u : json.readTree(dir.resolve("users.json").toFile())) {
            // fresh ids: user ids are global, and the dataset's may already exist in another tenant
            UUID id = UUID.randomUUID();
            String email = u.get("email").asString();
            userIds.put(email, id);
            names.put(email, u.get("display_name").asString());
            users.add(new IdentitySnapshot.User(id, email, u.get("display_name").asString(), id.toString(),
                    Map.of("title", u.get("title").asString())));
        }
        var groups = new ArrayList<IdentitySnapshot.Group>();
        for (JsonNode g : json.readTree(dir.resolve("groups.json").toFile())) {
            groups.add(new IdentitySnapshot.Group(UUID.randomUUID(), g.get("key").asString(), g.get("name").asString(),
                    g.path("parent").isNull() ? null : g.path("parent").asString(null), null));
        }
        var memberships = new ArrayList<IdentitySnapshot.Membership>();
        for (JsonNode m : json.readTree(dir.resolve("memberships.json").toFile())) {
            memberships.add(IdentitySnapshot.Membership.user(m.get("group").asString(), m.get("user").asString()));
        }
        tenant = identity.importSnapshot(slug, slug, new IdentitySnapshot(users, groups, memberships)).tenant().id();
        var connector = connectors.create(new CreateConnector(slug, "kayzen", "Kayzen", Map.of("path", dir.toString()),
                Map.of(), true, null));
        assertThat(connectors.syncNow(connector.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);
    }
}
