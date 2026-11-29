package com.teambrain.permissions;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.CreateConnector;
import com.teambrain.connectors.SyncResult;
import com.teambrain.documents.internal.DocumentReads;
import com.teambrain.identity.IdentitySnapshot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Production against the Kayzen generator's own ground truth. truth.json lists, for every object,
 * exactly who may read it; it's computed in Python from the generator's data model, so it shares
 * nothing with this code base. Loads the real dataset (200 users, 14 nested groups, 2,000
 * objects) into a fresh tenant through the production import and the Kayzen connector.
 *
 * <p>The early filter is compared for every user x every object (400,000 pairs); the late check
 * for a fixed-seed sample of 10,000 pairs.
 */
class KayzenTruthOracleTests extends PermissionTestSupport {

    @Autowired
    ConnectorService connectors;

    @Autowired
    DocumentReads reads;

    @Autowired
    JsonMapper json;

    static Path dataDir() {
        String env = System.getenv("KAYZEN_DATA_DIR");
        return Path.of(env != null ? env : "../../kayzen/generated/kayzen-technology").toAbsolutePath().normalize();
    }

    @Test
    void everyUserSeesExactlyWhatTheGeneratorSaysTheyMay() throws IOException {
        Path dir = dataDir();
        if (!Files.isRegularFile(dir.resolve("truth.json"))) {
            // CI generates the dataset first and sets TB_REQUIRE_KAYZEN_DATA, so it can't be skipped there
            assertThat(System.getenv("TB_REQUIRE_KAYZEN_DATA")).as("Kayzen dataset missing at " + dir).isNull();
            Assumptions.abort("no Kayzen dataset at " + dir + "; run `make kayzen-generate` first");
        }
        JsonNode truth = json.readTree(dir.resolve("truth.json").toFile());
        String slug = "kayzen-oracle-" + UUID.randomUUID().toString().substring(0, 6);

        // users, groups and memberships through the production import
        var users = new ArrayList<IdentitySnapshot.User>();
        for (JsonNode u : json.readTree(dir.resolve("users.json").toFile())) {
            // fresh ids: user and group ids are global, the dataset's may already exist in another tenant
            users.add(new IdentitySnapshot.User(UUID.randomUUID(), u.get("email").asString(),
                    u.get("display_name").asString(), null, Map.of()));
        }
        var groups = new ArrayList<IdentitySnapshot.Group>();
        for (JsonNode g : json.readTree(dir.resolve("groups.json").toFile())) {
            groups.add(new IdentitySnapshot.Group(UUID.randomUUID(), g.get("key").asString(),
                    g.get("name").asString(), g.path("parent").isNull() ? null : g.path("parent").asString(null), null));
        }
        var memberships = new ArrayList<IdentitySnapshot.Membership>();
        for (JsonNode m : json.readTree(dir.resolve("memberships.json").toFile())) {
            memberships.add(IdentitySnapshot.Membership.user(m.get("group").asString(), m.get("user").asString()));
        }
        var tenant = identityImport.importSnapshot(slug, "Kayzen oracle", new IdentitySnapshot(users, groups, memberships))
                .tenant();

        // documents through the real Kayzen connector
        var connector = connectors.create(new CreateConnector(slug, "kayzen", "Kayzen", Map.of("path", dir.toString()),
                Map.of(), true, null));
        assertThat(connectors.syncNow(connector.id()).status()).isEqualTo(SyncResult.Status.SUCCEEDED);

        Map<String, UUID> docIds = new HashMap<>();
        jdbc.sql("SELECT external_id, id FROM document WHERE tenant_id = ?").param(tenant.id())
                .query(rs -> {
                    docIds.put(rs.getString(1), rs.getObject(2, UUID.class));
                });

        // expected readers per object, straight from truth.json
        var allEmails = new ArrayList<String>();
        truth.get("users").propertyNames().forEach(allEmails::add);
        Map<String, Set<String>> readers = new LinkedHashMap<>();
        for (var e : truth.get("objects").properties()) {
            JsonNode o = e.getValue();
            var who = new HashSet<String>();
            if (!o.path("deleted").asBoolean(false)) {
                if (o.get("readers").isString()) {
                    who.addAll(allEmails);  // "all_employees"
                } else {
                    o.get("readers").forEach(r -> who.add(r.asString()));
                }
            }
            readers.put(e.getKey(), who);
        }
        assertThat(docIds.keySet()).containsAll(readers.keySet());

        Map<String, UUID> userIds = new HashMap<>();
        users.forEach(u -> userIds.put(u.email(), u.id()));

        long earlyChecks = 0;
        long grants = 0;
        var mismatches = new ArrayList<String>();
        for (String email : allEmails) {
            var ref = new UserRef(tenant.id(), userIds.get(email));
            var visible = new HashSet<UUID>();
            reads.visible(tenant.id(), principals.principalsOf(ref).principals(), null, 100_000)
                    .forEach(d -> visible.add(d.id()));
            for (var r : readers.entrySet()) {
                boolean expected = r.getValue().contains(email);
                boolean actual = visible.contains(docIds.get(r.getKey()));
                earlyChecks++;
                grants += expected ? 1 : 0;
                if (expected != actual) {
                    mismatches.add((actual ? "LEAK " : "WRONG DENIAL ") + email + " -> " + r.getKey());
                }
            }
        }

        var random = new Random(20261128);
        var emails = List.copyOf(allEmails);
        var objects = List.copyOf(readers.keySet());
        int lateChecks = 10_000;
        for (int n = 0; n < lateChecks; n++) {
            String email = emails.get(random.nextInt(emails.size()));
            String object = objects.get(random.nextInt(objects.size()));
            boolean expected = readers.get(object).contains(email);
            boolean actual = access.canRead(new UserRef(tenant.id(), userIds.get(email)), docIds.get(object)).allowed();
            if (expected != actual) {
                mismatches.add((actual ? "LEAK canRead " : "WRONG DENIAL canRead ") + email + " -> " + object);
            }
        }
        System.out.printf("Kayzen oracle: users=%d objects=%d early-filter pairs=%d (readable %d) late-check sample=%d mismatches=%d%n",
                emails.size(), objects.size(), earlyChecks, grants, lateChecks, mismatches.size());
        assertThat(mismatches).as("mismatches against truth.json").isEmpty();
    }
}
