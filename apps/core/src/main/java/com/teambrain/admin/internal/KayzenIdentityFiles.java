package com.teambrain.admin.internal;

import com.teambrain.identity.IdentitySnapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

/** Reads users/groups/memberships written by the Kayzen generator (kayzen/kayzen_gen). */
class KayzenIdentityFiles {

    record TenantFile(String slug, String name, String domain) {
    }

    record UserFile(String id, String key, String email, String displayName, String team, String title,
            String manager) {
    }

    record GroupFile(String id, String key, String name, String parent, String kind) {
    }

    record MembershipFile(String group, String user) {
    }

    private final Path dir;
    private final JsonMapper json;

    KayzenIdentityFiles(Path dir, JsonMapper json) {
        if (!Files.isRegularFile(dir.resolve("manifest.json"))) {
            throw new IllegalStateException("No Kayzen dataset at " + dir.toAbsolutePath()
                    + " (run: make kayzen-generate)");
        }
        this.dir = dir;
        this.json = json.rebuild()
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
    }

    TenantFile tenant() {
        return read("tenant.json", new TypeReference<>() { });
    }

    IdentitySnapshot snapshot() {
        List<UserFile> users = read("users.json", new TypeReference<>() { });
        List<GroupFile> groups = read("groups.json", new TypeReference<>() { });
        List<MembershipFile> memberships = read("memberships.json", new TypeReference<>() { });
        return new IdentitySnapshot(
                users.stream().map(u -> new IdentitySnapshot.User(UUID.fromString(u.id()), u.email(), u.displayName(),
                        // Keycloak users are created with the same id, so it doubles as the IdP subject
                        u.id(),
                        Map.of("employee_key", u.key(), "team", u.team(), "title", u.title(),
                                "manager", u.manager() == null ? "" : u.manager())))
                        .toList(),
                groups.stream().map(g -> new IdentitySnapshot.Group(UUID.fromString(g.id()), g.key(), g.name(),
                        g.parent(), g.key())).toList(),
                memberships.stream().map(m -> IdentitySnapshot.Membership.user(m.group(), m.user())).toList());
    }

    private <T> T read(String file, TypeReference<T> type) {
        try {
            return json.readValue(Files.readString(dir.resolve(file)), type);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
