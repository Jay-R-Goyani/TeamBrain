package com.teambrain.identity;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Source users/groups and their mapping to TeamBrain users. Mapping, in order, never by name:
 * a locked manual mapping; app_user.attributes.source_ids.&lt;source&gt;; a verified email that
 * exactly one user has. A mapping that stops matching is removed, and a user already taken by
 * another account of the same source is left for an admin.
 */
@Service
public class SourceIdentities {

    private static final Logger log = LoggerFactory.getLogger(SourceIdentities.class);

    private final JdbcClient jdbc;
    private final JsonMapper json;

    SourceIdentities(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Result(int users, int groups, int groupsWithMembers, int mapped, int unmapped) {
    }

    public record Identity(UUID id, String source, String kind, String sourceId, String email, boolean emailVerified,
            String displayName, String status, UUID userId, String mappingMethod, boolean mappingLocked) {
    }

    @Transactional
    public Result apply(UUID tenantId, String source, SourceIdentityBatch batch, UUID runId) {
        int mapped = 0;
        int unmapped = 0;
        for (var u : batch.users()) {
            jdbc.sql("""
                    INSERT INTO source_identity (tenant_id, source, kind, source_id, email, email_verified, display_name,
                        status, attributes, last_seen_run)
                    VALUES (:t, :s, 'user', :id, lower(:email), :verified, :name, :status, :attrs::jsonb, :run)
                    ON CONFLICT (tenant_id, source, kind, source_id) DO UPDATE SET
                        email = EXCLUDED.email, email_verified = EXCLUDED.email_verified,
                        display_name = EXCLUDED.display_name, status = EXCLUDED.status,
                        attributes = EXCLUDED.attributes,
                        last_seen_run = COALESCE(EXCLUDED.last_seen_run, source_identity.last_seen_run),
                        last_synced_at = now(), updated_at = now()
                    """)
                    .param("t", tenantId).param("s", source).param("id", u.sourceId())
                    .param("email", u.email()).param("verified", u.emailVerified() && u.email() != null)
                    .param("name", u.displayName()).param("status", u.active() ? "active" : "inactive")
                    .param("attrs", json.writeValueAsString(u.attributes() == null ? Map.of() : u.attributes()))
                    .param("run", runId)
                    .update();
            if (map(tenantId, source, u.sourceId())) {
                mapped++;
            } else {
                unmapped++;
            }
        }
        for (var g : batch.groups()) {
            upsertGroup(tenantId, source, g.sourceId(), g.name(), g.attributes(), runId);
        }
        for (var gm : batch.members()) {
            upsertGroup(tenantId, source, gm.groupSourceId(), null, null, runId);
            jdbc.sql("DELETE FROM source_membership WHERE tenant_id = ? AND source = ? AND group_source_id = ?")
                    .params(tenantId, source, gm.groupSourceId()).update();
            for (var m : new HashSet<>(gm.members())) {
                jdbc.sql("""
                        INSERT INTO source_membership (tenant_id, source, group_source_id, member_kind, member_source_id)
                        VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                        """).params(tenantId, source, gm.groupSourceId(), m.kind(), m.sourceId()).update();
            }
            jdbc.sql("""
                    UPDATE source_identity SET members_synced = true, updated_at = now()
                    WHERE tenant_id = ? AND source = ? AND kind = 'group' AND source_id = ?
                    """).params(tenantId, source, gm.groupSourceId()).update();
        }
        return new Result(batch.users().size(), batch.groups().size(), batch.members().size(), mapped, unmapped);
    }

    private void upsertGroup(UUID tenantId, String source, String id, String name, Map<String, Object> attrs,
            UUID runId) {
        jdbc.sql("""
                INSERT INTO source_identity (tenant_id, source, kind, source_id, display_name, attributes, last_seen_run)
                VALUES (:t, :s, 'group', :id, :name, :attrs::jsonb, :run)
                ON CONFLICT (tenant_id, source, kind, source_id) DO UPDATE SET
                    display_name = COALESCE(EXCLUDED.display_name, source_identity.display_name),
                    attributes = CASE WHEN :hasAttrs THEN EXCLUDED.attributes ELSE source_identity.attributes END,
                    status = 'active',
                    last_seen_run = COALESCE(EXCLUDED.last_seen_run, source_identity.last_seen_run),
                    last_synced_at = now(), updated_at = now()
                """)
                .param("t", tenantId).param("s", source).param("id", id).param("name", name)
                .param("attrs", json.writeValueAsString(attrs == null ? Map.of() : attrs))
                .param("hasAttrs", attrs != null).param("run", runId)
                .update();
    }

    /** Applies the mapping rules to one user identity. Returns whether it ends up mapped. */
    private boolean map(UUID tenantId, String source, String sourceId) {
        var current = jdbc.sql("""
                SELECT id, email, email_verified, user_id, mapping_locked FROM source_identity
                WHERE tenant_id = ? AND source = ? AND kind = 'user' AND source_id = ?
                """).params(tenantId, source, sourceId).query().singleRow();
        UUID identityId = (UUID) current.get("id");
        UUID mappedUser = (UUID) current.get("user_id");
        if (Boolean.TRUE.equals(current.get("mapping_locked"))) {
            return mappedUser != null;
        }

        String method = null;
        UUID candidate = jdbc.sql("""
                SELECT id FROM app_user WHERE tenant_id = ? AND attributes -> 'source_ids' ->> ? = ?
                """).params(tenantId, source, sourceId).query(UUID.class).optional().orElse(null);
        if (candidate != null) {
            method = "source_id";
        } else if (Boolean.TRUE.equals(current.get("email_verified")) && current.get("email") != null) {
            candidate = jdbc.sql("SELECT id FROM app_user WHERE tenant_id = ? AND email = ?")
                    .params(tenantId, current.get("email")).query(UUID.class).optional().orElse(null);
            method = candidate == null ? null : "verified_email";
        }

        if (candidate != null) {
            boolean taken = jdbc.sql("""
                    SELECT count(*) FROM source_identity WHERE tenant_id = ? AND source = ? AND user_id = ?
                      AND id <> ? AND status <> 'deleted'
                    """).params(tenantId, source, candidate, identityId).query(Long.class).single() > 0;
            if (taken) {
                log.warn("Not mapping {} identity {}: its user is already mapped to another {} account",
                        source, identityId, source);
                candidate = null;
                method = null;
            }
        }
        if (!Objects.equals(candidate, mappedUser)) {
            jdbc.sql("UPDATE source_identity SET user_id = ?, mapping_method = ?, updated_at = now() WHERE id = ?")
                    .params(candidate, method, identityId).update();
        }
        return candidate != null;
    }

    /** After a full pass: identities not seen in it are marked deleted and lose their memberships. */
    @Transactional
    public int sweep(UUID tenantId, String source, UUID runId) {
        var gone = jdbc.sql("""
                UPDATE source_identity SET status = 'deleted', updated_at = now()
                WHERE tenant_id = ? AND source = ? AND status <> 'deleted' AND last_seen_run IS DISTINCT FROM ?
                RETURNING kind, source_id
                """).params(tenantId, source, runId).query().listOfRows();
        for (var row : gone) {
            if ("group".equals(row.get("kind"))) {
                jdbc.sql("DELETE FROM source_membership WHERE tenant_id = ? AND source = ? AND group_source_id = ?")
                        .params(tenantId, source, row.get("source_id")).update();
            }
            jdbc.sql("""
                    DELETE FROM source_membership WHERE tenant_id = ? AND source = ? AND member_kind = ?
                      AND member_source_id = ?
                    """).params(tenantId, source, row.get("kind"), row.get("source_id")).update();
        }
        return gone.size();
    }

    /** Active members, following nested groups. Empty if any group's members are unknown: grant nobody. */
    public Optional<Set<String>> userMembers(UUID tenantId, String source, String groupSourceId) {
        var rows = jdbc.sql("""
                WITH RECURSIVE g(id) AS (
                    SELECT CAST(:g AS text)
                    UNION
                    SELECT m.member_source_id FROM source_membership m JOIN g ON m.group_source_id = g.id
                    WHERE m.tenant_id = :t AND m.source = :s AND m.member_kind = 'group')
                SELECT g.id, si.members_synced, si.status FROM g
                LEFT JOIN source_identity si ON si.tenant_id = :t AND si.source = :s AND si.kind = 'group'
                    AND si.source_id = g.id
                """).param("g", groupSourceId).param("t", tenantId).param("s", source).query().listOfRows();
        for (var r : rows) {
            if (!Boolean.TRUE.equals(r.get("members_synced")) || "deleted".equals(r.get("status"))) {
                return Optional.empty();
            }
        }
        List<String> groups = rows.stream().map(r -> (String) r.get("id")).toList();
        var users = jdbc.sql("""
                SELECT DISTINCT m.member_source_id FROM source_membership m
                JOIN source_identity si ON si.tenant_id = m.tenant_id AND si.source = m.source AND si.kind = 'user'
                    AND si.source_id = m.member_source_id AND si.status = 'active'
                WHERE m.tenant_id = :t AND m.source = :s AND m.member_kind = 'user' AND m.group_source_id IN (:groups)
                """).param("t", tenantId).param("s", source).param("groups", groups).query(String.class).list();
        return Optional.of(new HashSet<>(users));
    }

    public List<Identity> list(UUID tenantId, String source, boolean unmappedOnly) {
        var sql = new StringBuilder("""
                SELECT id, source, kind, source_id, email, email_verified, display_name, status, user_id,
                       mapping_method, mapping_locked
                FROM source_identity WHERE tenant_id = :t""");
        if (source != null) {
            sql.append(" AND source = :s");
        }
        if (unmappedOnly) {
            sql.append(" AND kind = 'user' AND user_id IS NULL AND status = 'active'");
        }
        sql.append(" ORDER BY source, kind, source_id LIMIT 5000");
        var stmt = jdbc.sql(sql.toString()).param("t", tenantId);
        if (source != null) {
            stmt = stmt.param("s", source);
        }
        return stmt.query(Identity.class).list();
    }

    public Optional<Identity> find(UUID id) {
        return jdbc.sql("""
                SELECT id, source, kind, source_id, email, email_verified, display_name, status, user_id,
                       mapping_method, mapping_locked
                FROM source_identity WHERE id = ?""").param(id).query(Identity.class).optional();
    }

    /** Admin mapping, locked against automatic changes (null user = unlink and keep it unlinked). */
    @Transactional
    public Identity setMapping(UUID identityId, UUID userId) {
        var identity = find(identityId).orElseThrow(() -> new IllegalArgumentException("unknown identity " + identityId));
        if (!"user".equals(identity.kind())) {
            throw new IllegalArgumentException("only user identities can be mapped");
        }
        if (userId != null) {
            boolean sameTenant = jdbc.sql("""
                    SELECT count(*) FROM app_user u JOIN source_identity si ON si.tenant_id = u.tenant_id
                    WHERE u.id = ? AND si.id = ?""").params(userId, identityId).query(Long.class).single() == 1;
            if (!sameTenant) {
                throw new IllegalArgumentException("user " + userId + " is not in the identity's tenant");
            }
            boolean lockedElsewhere = jdbc.sql("""
                    SELECT count(*) FROM source_identity WHERE source = ? AND user_id = ? AND id <> ? AND mapping_locked""")
                    .params(identity.source(), userId, identityId).query(Long.class).single() > 0;
            if (lockedElsewhere) {
                throw new IllegalArgumentException("that user is already mapped by hand to another "
                        + identity.source() + " account; unmap it first");
            }
            jdbc.sql("""
                    UPDATE source_identity SET user_id = NULL, mapping_method = NULL
                    WHERE source = ? AND user_id = ? AND id <> ? AND NOT mapping_locked""")
                    .params(identity.source(), userId, identityId).update();
        }
        jdbc.sql("""
                UPDATE source_identity SET user_id = ?, mapping_method = ?, mapping_locked = true, updated_at = now()
                WHERE id = ?""").params(userId, userId == null ? null : "manual", identityId).update();
        return find(identityId).orElseThrow();
    }

    @Transactional
    public Identity unlock(UUID identityId) {
        var identity = find(identityId).orElseThrow(() -> new IllegalArgumentException("unknown identity " + identityId));
        jdbc.sql("UPDATE source_identity SET mapping_locked = false, updated_at = now() WHERE id = ?")
                .param(identityId).update();
        var tenantId = jdbc.sql("SELECT tenant_id FROM source_identity WHERE id = ?").param(identityId)
                .query(UUID.class).single();
        map(tenantId, identity.source(), identity.sourceId());
        return find(identityId).orElseThrow();
    }

    /** Ids of everything in {@code ids} that this source knows as an active user. */
    public List<String> activeUsers(UUID tenantId, String source, List<String> ids) {
        if (ids.isEmpty()) {
            return new ArrayList<>();
        }
        return jdbc.sql("""
                SELECT source_id FROM source_identity WHERE tenant_id = :t AND source = :s AND kind = 'user'
                  AND status = 'active' AND source_id IN (:ids)""")
                .param("t", tenantId).param("s", source).param("ids", ids).query(String.class).list();
    }
}
