package com.teambrain.identity;

import com.teambrain.identity.UserAccess.SourceRef;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** TeamBrain users: lookup, status, and everything needed to work out what they can read. */
@Service
public class Users {

    private final JdbcClient jdbc;
    private final ApplicationEventPublisher events;

    Users(JdbcClient jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    public record User(UUID id, UUID tenantId, String email, String displayName, String status, String idpSubject) {
    }

    public Optional<User> find(UUID tenantId, UUID userId) {
        return jdbc.sql("""
                SELECT id, tenant_id, email, display_name, status, idp_subject FROM app_user
                WHERE tenant_id = ? AND id = ?""").params(tenantId, userId).query(User.class).optional();
    }

    /** The user a login token belongs to: {@code sub} must match within the tenant. */
    public Optional<User> findBySubject(UUID tenantId, String subject) {
        return jdbc.sql("""
                SELECT id, tenant_id, email, display_name, status, idp_subject FROM app_user
                WHERE tenant_id = ? AND idp_subject = ?""").params(tenantId, subject).query(User.class).optional();
    }

    /** A user as the workspace admin pages list them: direct group memberships by name. */
    public record Member(UUID id, String email, String displayName, String status, List<String> groups) {
    }

    /** Users of a tenant whose name or email contains {@code query} (all when blank), by name. */
    public List<Member> members(UUID tenantId, String query, int limit) {
        String like = query == null || query.isBlank() ? "%"
                : "%" + query.strip().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%")
                        .replace("_", "\\_") + "%";
        return jdbc.sql("""
                SELECT u.id, u.email, u.display_name, u.status,
                       coalesce(array_agg(g.name ORDER BY g.name) FILTER (WHERE g.name IS NOT NULL), '{}') AS groups
                FROM app_user u
                LEFT JOIN group_member m ON m.tenant_id = u.tenant_id AND m.member_user_id = u.id
                LEFT JOIN user_group g ON g.tenant_id = m.tenant_id AND g.id = m.group_id
                WHERE u.tenant_id = :t AND (lower(u.display_name) LIKE :q ESCAPE '\\' OR u.email LIKE :q ESCAPE '\\')
                GROUP BY u.id ORDER BY u.display_name LIMIT :limit""")
                .param("t", tenantId).param("q", like).param("limit", limit)
                .query((rs, n) -> new Member(rs.getObject("id", UUID.class), rs.getString("email"),
                        rs.getString("display_name"), rs.getString("status"),
                        List.of((String[]) rs.getArray("groups").getArray())))
                .list();
    }

    /** A person as the company directory knows them: title from the profile, direct groups as teams. */
    public record DirectoryEntry(UUID id, String email, String displayName, String status, String title,
            List<Team> teams) {
    }

    public record Team(String key, String name) {
    }

    /** Every user of a tenant with their title and direct groups (the knowledge graph's people and teams). */
    public List<DirectoryEntry> directory(UUID tenantId) {
        var teams = new HashMap<UUID, List<Team>>();
        jdbc.sql("""
                SELECT m.member_user_id, g.group_key, g.name FROM group_member m
                JOIN user_group g ON g.tenant_id = m.tenant_id AND g.id = m.group_id
                WHERE m.tenant_id = ? AND m.member_user_id IS NOT NULL ORDER BY g.name""")
                .param(tenantId)
                .query(rs -> {
                    teams.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                            .add(new Team(rs.getString(2), rs.getString(3)));
                });
        return jdbc.sql("""
                SELECT id, email, display_name, status, attributes ->> 'title' FROM app_user
                WHERE tenant_id = ? ORDER BY display_name""")
                .param(tenantId)
                .query((rs, n) -> {
                    UUID id = rs.getObject(1, UUID.class);
                    return new DirectoryEntry(id, rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                            List.copyOf(teams.getOrDefault(id, List.of())));
                })
                .list();
    }

    public record GroupSummary(String key, String name, int memberCount) {
    }

    /** Groups of a tenant with how many users are direct members. */
    public List<GroupSummary> groups(UUID tenantId) {
        return jdbc.sql("""
                SELECT g.group_key, g.name, count(m.member_user_id) AS members
                FROM user_group g LEFT JOIN group_member m ON m.tenant_id = g.tenant_id AND m.group_id = g.id
                WHERE g.tenant_id = ? GROUP BY g.id ORDER BY g.name""")
                .param(tenantId)
                .query((rs, n) -> new GroupSummary(rs.getString(1), rs.getString(2), rs.getInt(3)))
                .list();
    }

    /** Number of users by status ({@code active}, {@code disabled}). */
    public Map<String, Long> countByStatus(UUID tenantId) {
        var out = new TreeMap<String, Long>(Map.of("active", 0L, "disabled", 0L));
        jdbc.sql("SELECT status, count(*) FROM app_user WHERE tenant_id = ? GROUP BY status").param(tenantId)
                .query(rs -> {
                    out.put(rs.getString(1), rs.getLong(2));
                });
        return out;
    }

    @Transactional
    public User setStatus(UUID tenantId, UUID userId, String status) {
        if (!"active".equals(status) && !"disabled".equals(status)) {
            throw new IllegalArgumentException("status must be active or disabled");
        }
        var user = find(tenantId, userId).orElseThrow(() -> new IllegalArgumentException("unknown user " + userId));
        if (!user.status().equals(status)) {
            jdbc.sql("UPDATE app_user SET status = ?, updated_at = now() WHERE tenant_id = ? AND id = ?")
                    .params(status, tenantId, userId).update();
            events.publishEvent(new UserStatusChanged(tenantId, userId, status));
        }
        return find(tenantId, userId).orElseThrow();
    }

    /**
     * One round trip. Group expansion uses UNION (not UNION ALL), so a group reached twice, or
     * groups that contain each other, are visited once and the recursion ends. Every table is
     * filtered by tenant; the composite foreign keys keep edges inside the tenant too.
     */
    public Optional<UserAccess> access(UUID tenantId, UUID userId) {
        var rows = jdbc.sql("""
                WITH RECURSIVE
                me AS (
                    SELECT u.email, u.status, t.slug, t.status AS tenant_status
                    FROM app_user u JOIN tenant t ON t.id = u.tenant_id
                    WHERE u.tenant_id = :t AND u.id = :u),
                -- child -> parent: members of the child are members of the parent
                edges AS (
                    SELECT member_group_id AS child, group_id AS parent FROM group_member
                    WHERE tenant_id = :t AND member_group_id IS NOT NULL
                    UNION ALL
                    SELECT id, parent_group_id FROM user_group WHERE tenant_id = :t AND parent_group_id IS NOT NULL),
                groups(id) AS (
                    SELECT group_id FROM group_member WHERE tenant_id = :t AND member_user_id = :u
                    UNION
                    SELECT e.parent FROM edges e JOIN groups g ON e.child = g.id),
                accounts AS (
                    SELECT source, source_id FROM source_identity
                    WHERE tenant_id = :t AND user_id = :u AND kind = 'user' AND status = 'active'),
                source_groups(source, id) AS (
                    SELECT m.source, m.group_source_id FROM source_membership m
                    JOIN accounts a ON a.source = m.source AND a.source_id = m.member_source_id
                    WHERE m.tenant_id = :t AND m.member_kind = 'user'
                    UNION
                    -- only through groups that still exist
                    SELECT m.source, m.group_source_id FROM source_membership m
                    JOIN source_groups sg ON sg.source = m.source AND sg.id = m.member_source_id
                    JOIN source_identity gi ON gi.tenant_id = :t AND gi.source = sg.source AND gi.kind = 'group'
                        AND gi.source_id = sg.id AND gi.status = 'active'
                    WHERE m.tenant_id = :t AND m.member_kind = 'group')
                SELECT 'me' AS kind, email AS a, status AS b, slug AS c, tenant_status AS d FROM me
                UNION ALL
                SELECT 'group', ug.group_key, NULL, NULL, NULL FROM user_group ug JOIN groups g ON g.id = ug.id
                WHERE ug.tenant_id = :t
                UNION ALL
                SELECT 'account', source, source_id, NULL, NULL FROM accounts
                UNION ALL
                SELECT 'source_group', sg.source, sg.id, NULL, NULL FROM source_groups sg
                JOIN source_identity gi ON gi.tenant_id = :t AND gi.source = sg.source AND gi.kind = 'group'
                    AND gi.source_id = sg.id AND gi.status = 'active'
                """).param("t", tenantId).param("u", userId).query().listOfRows();

        String email = null;
        String slug = null;
        boolean userActive = false;
        boolean tenantActive = false;
        var groups = new ArrayList<String>();
        var accounts = new ArrayList<SourceRef>();
        var sourceGroups = new ArrayList<SourceRef>();
        for (var r : rows) {
            String a = (String) r.get("a");
            String b = (String) r.get("b");
            switch ((String) r.get("kind")) {
                case "me" -> {
                    email = a;
                    userActive = "active".equals(b);
                    slug = (String) r.get("c");
                    tenantActive = "active".equals(r.get("d"));
                }
                case "group" -> groups.add(a);
                case "account" -> accounts.add(new SourceRef(a, b));
                default -> sourceGroups.add(new SourceRef(a, b));
            }
        }
        if (email == null) {
            return Optional.empty();
        }
        return Optional.of(new UserAccess(tenantId, slug, tenantActive, userId, email, userActive, groups, accounts,
                sourceGroups));
    }

    /** Users in a TeamBrain group, including members of nested groups and subgroups. */
    public List<UUID> groupMembers(UUID tenantId, String groupKey) {
        return jdbc.sql("""
                WITH RECURSIVE
                edges AS (
                    SELECT member_group_id AS child, group_id AS parent FROM group_member
                    WHERE tenant_id = :t AND member_group_id IS NOT NULL
                    UNION ALL
                    SELECT id, parent_group_id FROM user_group WHERE tenant_id = :t AND parent_group_id IS NOT NULL),
                below(id) AS (
                    SELECT id FROM user_group WHERE tenant_id = :t AND group_key = :key
                    UNION
                    SELECT e.child FROM edges e JOIN below b ON e.parent = b.id)
                SELECT DISTINCT gm.member_user_id FROM group_member gm JOIN below b ON gm.group_id = b.id
                WHERE gm.tenant_id = :t AND gm.member_user_id IS NOT NULL
                ORDER BY 1
                """).param("t", tenantId).param("key", groupKey).query(UUID.class).list();
    }
}
