package com.teambrain.permissions;

import com.teambrain.documents.DocumentDeletion;
import com.teambrain.documents.DocumentWrite;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.IdentitySnapshot;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.SourceIdentityBatch;
import com.teambrain.identity.Users;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Builds small permission worlds through the production services (identity import, source
 * identity sync, document writes), so the same events and invalidations fire as in real use.
 */
public final class PermissionFixtures {

    private static final AtomicLong VERSIONS = new AtomicLong(1);

    final JdbcClient jdbc;
    final IdentityImport identityImport;
    final SourceIdentities sourceIdentities;
    final Users users;
    final Documents documents;

    public PermissionFixtures(JdbcClient jdbc, IdentityImport identityImport, SourceIdentities sourceIdentities, Users users,
            Documents documents) {
        this.jdbc = jdbc;
        this.identityImport = identityImport;
        this.sourceIdentities = sourceIdentities;
        this.users = users;
        this.documents = documents;
    }

    public TestTenant tenant(String prefix) {
        var t = new TestTenant(prefix + "-" + UUID.randomUUID().toString().substring(0, 8));
        t.sync();
        return t;
    }

    public final class TestTenant {
        public final String slug;
        public UUID id;
        public final Map<String, IdentitySnapshot.User> userRows = new LinkedHashMap<>();
        public final Map<String, IdentitySnapshot.Group> groupRows = new LinkedHashMap<>();
        public final List<IdentitySnapshot.Membership> memberships = new ArrayList<>();
        public final Map<String, UUID> docs = new HashMap<>();
        public final Map<String, List<String>> acls = new HashMap<>();

        TestTenant(String slug) {
            this.slug = slug;
        }

        /** Users are named; their email is {@code <name>@x.test} in every tenant (on purpose). */
        public UUID user(String name) {
            // like Kayzen: the identity provider's subject is the user's id
            var row = userRows.computeIfAbsent(name, n -> {
                UUID id = UUID.randomUUID();
                return new IdentitySnapshot.User(id, email(n), n, id.toString(), Map.of());
            });
            return row.id();
        }

        public String email(String name) {
            return name + "@x.test";
        }

        public TestTenant group(String key, String parentKey) {
            groupRows.put(key, new IdentitySnapshot.Group(UUID.randomUUID(), key, key, parentKey, null));
            return this;
        }

        public TestTenant group(String key) {
            return group(key, null);
        }

        public TestTenant member(String group, String userName) {
            user(userName);
            memberships.add(IdentitySnapshot.Membership.user(group, email(userName)));
            return this;
        }

        public TestTenant subgroup(String parent, String child) {
            memberships.add(IdentitySnapshot.Membership.group(parent, child));
            return this;
        }

        public TestTenant removeMember(String group, String userName) {
            memberships.remove(IdentitySnapshot.Membership.user(group, email(userName)));
            return this;
        }

        public TestTenant removeSubgroup(String parent, String child) {
            memberships.remove(IdentitySnapshot.Membership.group(parent, child));
            return this;
        }

        /** Imports users, groups and memberships (the production import path). */
        public TestTenant sync() {
            var result = identityImport.importSnapshot(slug, slug, new IdentitySnapshot(
                    List.copyOf(userRows.values()), List.copyOf(groupRows.values()), List.copyOf(memberships)));
            id = result.tenant().id();
            return this;
        }

        public UserRef ref(String name) {
            return new UserRef(id, userRows.get(name).id());
        }

        public void disable(String name) {
            users.setStatus(id, userRows.get(name).id(), "disabled");
        }

        public void enable(String name) {
            users.setStatus(id, userRows.get(name).id(), "active");
        }

        /** Applies a batch of source users/groups/memberships, as a connector sync would. */
        public void source(String source, SourceIdentityBatch batch) {
            sourceIdentities.apply(id, source, batch, null);
        }

        public UUID sourceIdentityId(String source, String sourceId) {
            return jdbc.sql("SELECT id FROM source_identity WHERE tenant_id = ? AND source = ? AND kind = 'user' AND source_id = ?")
                    .params(id, source, sourceId).query(UUID.class).single();
        }

        public UUID doc(String externalId, String... principals) {
            return write(externalId, true, principals);
        }

        public UUID quarantined(String externalId) {
            return write(externalId, false);
        }

        public UUID write(String externalId, boolean complete, String... principals) {
            var acl = new Acl(Arrays.asList(principals));
            documents.upsert(new DocumentWrite(id, slug, null, "test", externalId, VERSIONS.incrementAndGet(),
                    "Doc " + externalId, null, "doc", Instant.now(), Map.of(), acl,
                    ("content of " + externalId + " " + acl).getBytes(StandardCharsets.UTF_8), null, complete,
                    complete ? null : "test quarantine", Instant.now()));
            UUID docId = jdbc.sql("SELECT id FROM document WHERE tenant_id = ? AND source = 'test' AND external_id = ?")
                    .params(id, externalId).query(UUID.class).single();
            docs.put(externalId, docId);
            acls.put(externalId, acl.principals());
            return docId;
        }

        public void delete(String externalId) {
            documents.delete(new DocumentDeletion(id, null, "test", externalId, VERSIONS.incrementAndGet()));
        }

        /** Makes a document's permissions look {@code age} old. */
        public void age(String externalId, Duration age) {
            jdbc.sql("UPDATE document SET acl_observed_at = now() - make_interval(secs => ?) WHERE id = ?")
                    .params((double) age.toSeconds(), docs.get(externalId)).update();
        }

        public String all() {
            return "t:" + slug + ":all";
        }

        public String g(String key) {
            return "g:" + slug + ":" + key;
        }

        public String u(String name) {
            return "u:" + slug + ":" + email(name);
        }

        public String i(String source, String id) {
            return "i:" + slug + ":" + source + ":" + id;
        }

        public String s(String source, String id) {
            return "s:" + slug + ":" + source + ":" + id;
        }
    }
}
