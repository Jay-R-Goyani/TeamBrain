package com.teambrain.identity.internal;

import com.teambrain.identity.IdentitySnapshot;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class IdentityRepository {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    IdentityRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public int upsertUsers(UUID tenantId, List<IdentitySnapshot.User> users) {
        for (var u : users) {
            int rows = jdbc.sql("""
                    INSERT INTO app_user (id, tenant_id, idp_subject, email, display_name, attributes)
                    VALUES (:id, :tenant, :subject, lower(:email), :name, :attrs::jsonb)
                    ON CONFLICT (id) DO UPDATE SET
                        idp_subject = EXCLUDED.idp_subject, email = EXCLUDED.email,
                        display_name = EXCLUDED.display_name, attributes = EXCLUDED.attributes, updated_at = now()
                    WHERE app_user.tenant_id = EXCLUDED.tenant_id
                      AND (app_user.idp_subject, app_user.email, app_user.display_name, app_user.attributes)
                          IS DISTINCT FROM (EXCLUDED.idp_subject, EXCLUDED.email, EXCLUDED.display_name, EXCLUDED.attributes)
                    """)
                    .param("id", u.id())
                    .param("tenant", tenantId)
                    .param("subject", u.idpSubject())
                    .param("email", u.email())
                    .param("name", u.displayName())
                    .param("attrs", json.writeValueAsString(u.attributes() == null ? Map.of() : u.attributes()))
                    .update();
            if (rows == 0) {
                // either unchanged, or the id belongs to another tenant; the latter must not pass silently
                boolean ours = jdbc.sql("SELECT count(*) FROM app_user WHERE id = ? AND tenant_id = ?")
                        .params(u.id(), tenantId).query(Integer.class).single() == 1;
                if (!ours) {
                    throw new IllegalStateException("user id " + u.id() + " already exists in another tenant");
                }
            }
        }
        return users.size();
    }

    public int upsertGroups(UUID tenantId, List<IdentitySnapshot.Group> groups) {
        // insert parents before children so parent_group_id can be resolved
        Map<String, IdentitySnapshot.Group> byKey = new HashMap<>();
        groups.forEach(g -> byKey.put(g.key(), g));
        List<IdentitySnapshot.Group> ordered = new ArrayList<>();
        Set<String> done = new HashSet<>();
        for (var g : groups) {
            addWithParents(g, byKey, ordered, done, new HashSet<>());
        }
        for (var g : ordered) {
            jdbc.sql("""
                    INSERT INTO user_group (id, tenant_id, group_key, external_id, name, parent_group_id)
                    VALUES (:id, :tenant, :key, :external, :name,
                            (SELECT id FROM user_group WHERE tenant_id = :tenant AND group_key = :parent))
                    ON CONFLICT (tenant_id, group_key) DO UPDATE SET
                        external_id = EXCLUDED.external_id, name = EXCLUDED.name,
                        parent_group_id = EXCLUDED.parent_group_id, updated_at = now()
                    WHERE (user_group.external_id, user_group.name, user_group.parent_group_id)
                          IS DISTINCT FROM (EXCLUDED.external_id, EXCLUDED.name, EXCLUDED.parent_group_id)
                    """)
                    .param("id", g.id())
                    .param("tenant", tenantId)
                    .param("key", g.key())
                    .param("external", g.externalId())
                    .param("name", g.name())
                    .param("parent", g.parentKey())
                    .update();
        }
        return groups.size();
    }

    private static void addWithParents(IdentitySnapshot.Group g, Map<String, IdentitySnapshot.Group> byKey,
            List<IdentitySnapshot.Group> out, Set<String> done, Set<String> visiting) {
        if (done.contains(g.key())) {
            return;
        }
        if (!visiting.add(g.key())) {
            throw new IllegalArgumentException("group hierarchy has a cycle at " + g.key());
        }
        if (g.parentKey() != null) {
            var parent = byKey.get(g.parentKey());
            if (parent == null) {
                throw new IllegalArgumentException("group " + g.key() + " has unknown parent " + g.parentKey());
            }
            addWithParents(parent, byKey, out, done, visiting);
        }
        done.add(g.key());
        out.add(g);
    }

    public MembershipChanges replaceMemberships(UUID tenantId, List<IdentitySnapshot.Membership> memberships) {
        // load into a temp table, then diff against the current edges in one go
        jdbc.sql("""
                CREATE TEMP TABLE IF NOT EXISTS membership_import (
                    group_key text NOT NULL, user_email text, member_group_key text) ON COMMIT DROP
                """).update();
        jdbc.sql("TRUNCATE membership_import").update();
        for (var m : memberships) {
            if ((m.userEmail() == null) == (m.memberGroupKey() == null)) {
                throw new IllegalArgumentException("membership needs exactly one of user/group: " + m);
            }
            jdbc.sql("INSERT INTO membership_import VALUES (?, lower(?), ?)")
                    .params(m.groupKey(), m.userEmail(), m.memberGroupKey())
                    .update();
        }

        int unresolved = jdbc.sql("""
                SELECT count(*) FROM membership_import i
                LEFT JOIN user_group g ON g.tenant_id = :t AND g.group_key = i.group_key
                LEFT JOIN app_user u ON u.tenant_id = :t AND u.email = i.user_email
                LEFT JOIN user_group sg ON sg.tenant_id = :t AND sg.group_key = i.member_group_key
                WHERE g.id IS NULL OR (i.user_email IS NOT NULL AND u.id IS NULL)
                   OR (i.member_group_key IS NOT NULL AND sg.id IS NULL)
                """).param("t", tenantId).query(Integer.class).single();
        if (unresolved > 0) {
            throw new IllegalArgumentException(unresolved + " memberships refer to unknown users or groups");
        }

        int removed = jdbc.sql("""
                DELETE FROM group_member m
                WHERE m.tenant_id = :t AND NOT EXISTS (
                    SELECT 1 FROM membership_import i
                    JOIN user_group g ON g.tenant_id = :t AND g.group_key = i.group_key
                    LEFT JOIN app_user u ON u.tenant_id = :t AND u.email = i.user_email
                    LEFT JOIN user_group sg ON sg.tenant_id = :t AND sg.group_key = i.member_group_key
                    WHERE g.id = m.group_id
                      AND u.id IS NOT DISTINCT FROM m.member_user_id
                      AND sg.id IS NOT DISTINCT FROM m.member_group_id)
                """).param("t", tenantId).update();

        int addedUsers = jdbc.sql("""
                INSERT INTO group_member (tenant_id, group_id, member_user_id)
                SELECT :t, g.id, u.id FROM membership_import i
                JOIN user_group g ON g.tenant_id = :t AND g.group_key = i.group_key
                JOIN app_user u ON u.tenant_id = :t AND u.email = i.user_email
                ON CONFLICT DO NOTHING
                """).param("t", tenantId).update();
        int addedGroups = jdbc.sql("""
                INSERT INTO group_member (tenant_id, group_id, member_group_id)
                SELECT :t, g.id, sg.id FROM membership_import i
                JOIN user_group g ON g.tenant_id = :t AND g.group_key = i.group_key
                JOIN user_group sg ON sg.tenant_id = :t AND sg.group_key = i.member_group_key
                ON CONFLICT DO NOTHING
                """).param("t", tenantId).update();

        int total = jdbc.sql("SELECT count(*) FROM group_member WHERE tenant_id = ?")
                .param(tenantId).query(Integer.class).single();
        return new MembershipChanges(total, addedUsers + addedGroups, removed);
    }

    public record MembershipChanges(int total, int added, int removed) {
    }
}
