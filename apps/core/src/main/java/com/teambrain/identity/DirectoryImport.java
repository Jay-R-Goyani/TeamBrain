package com.teambrain.identity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * A workspace's company directory, loaded by its own administrator: people (email, name, title,
 * teams) and teams (key, name, parent team). This is how a real company's employees and teams get
 * into TeamBrain without the Kayzen seed. Existing people keep their id and sign-in; people not listed
 * keep their teams, unless {@code disableMissing} is set, which disables them (never the importer).
 *
 * <p>For the people listed, their team memberships become exactly what the import says.
 */
@Service
public class DirectoryImport {

    public static final int MAX_PEOPLE = 50_000;
    private static final Pattern GROUP_KEY = Pattern.compile("[a-z0-9][a-z0-9._-]{0,99}");
    private static final Pattern EMAIL = Pattern.compile("[^@\\s:,;]+@[^@\\s:,;]+\\.[^@\\s:,;]+");

    private final IdentityImport identityImport;
    private final Tenants tenants;
    private final Users users;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    DirectoryImport(IdentityImport identityImport, Tenants tenants, Users users, JdbcClient jdbc, JsonMapper json) {
        this.identityImport = identityImport;
        this.tenants = tenants;
        this.users = users;
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Person(String email, String name, String title, List<String> teams) {
    }

    public record Team(String key, String name, String parent) {
    }

    public record Directory(List<Person> people, List<Team> teams, Boolean disableMissing) {
    }

    public record Result(int people, int created, int teams, int memberships, int membershipsAdded,
            int membershipsRemoved, int disabled) {
    }

    /** Thrown for input the import refuses; the message is safe to show the administrator. */
    public static class InvalidDirectory extends IllegalArgumentException {
        public InvalidDirectory(String message) {
            super(message);
        }
    }

    @Transactional
    public Result importDirectory(UUID tenantId, Directory directory, UUID importedBy) {
        var tenant = tenants.findById(tenantId).orElseThrow();
        var people = normalize(directory.people());
        var teams = teams(directory.teams(), people.values());

        // existing users keep their id, sign-in subject and profile attributes
        var existing = new HashMap<String, Object[]>();
        jdbc.sql("SELECT email, id, idp_subject, attributes::text FROM app_user WHERE tenant_id = ?").param(tenantId)
                .query(rs -> {
                    existing.put(rs.getString(1), new Object[] {rs.getObject(2, UUID.class), rs.getString(3),
                            rs.getString(4)});
                });
        var snapshotUsers = new ArrayList<IdentitySnapshot.User>();
        var memberships = new ArrayList<IdentitySnapshot.Membership>();
        int created = 0;
        for (var p : people.values()) {
            var row = existing.get(p.email());
            UUID id = row == null ? UUID.randomUUID() : (UUID) row[0];
            String subject = row == null ? null : (String) row[1];
            created += row == null ? 1 : 0;
            Map<String, Object> attrs = new LinkedHashMap<>(row == null ? Map.of() : attributes((String) row[2]));
            if (p.title() != null) {
                attrs.put("title", p.title());
            }
            snapshotUsers.add(new IdentitySnapshot.User(id, p.email(), p.name(), subject, attrs));
            p.teams().forEach(t -> memberships.add(IdentitySnapshot.Membership.user(t, p.email())));
        }
        // the import replaces every membership edge, so carry over the ones it doesn't speak for:
        // teams of people not listed, and team-in-team edges
        jdbc.sql("""
                SELECT g.group_key, u.email, sg.group_key FROM group_member m
                JOIN user_group g ON g.tenant_id = m.tenant_id AND g.id = m.group_id
                LEFT JOIN app_user u ON u.tenant_id = m.tenant_id AND u.id = m.member_user_id
                LEFT JOIN user_group sg ON sg.tenant_id = m.tenant_id AND sg.id = m.member_group_id
                WHERE m.tenant_id = ?""").param(tenantId).query(rs -> {
                    String email = rs.getString(2);
                    if (email == null) {
                        memberships.add(IdentitySnapshot.Membership.group(rs.getString(1), rs.getString(3)));
                    } else if (!people.containsKey(email)) {
                        memberships.add(IdentitySnapshot.Membership.user(rs.getString(1), email));
                    }
                });
        // teams already in the workspace stay (with their parents), so carried-over edges resolve
        var known = new HashSet<String>();
        teams.forEach(t -> known.add(t.key()));
        jdbc.sql("""
                SELECT g.id, g.group_key, g.name, p.group_key, g.external_id FROM user_group g
                LEFT JOIN user_group p ON p.tenant_id = g.tenant_id AND p.id = g.parent_group_id
                WHERE g.tenant_id = ?""").param(tenantId).query(rs -> {
                    if (known.add(rs.getString(2))) {
                        teams.add(new IdentitySnapshot.Group(rs.getObject(1, UUID.class), rs.getString(2),
                                rs.getString(3), rs.getString(4), rs.getString(5)));
                    }
                });
        for (var t : teams) {
            if (t.parentKey() != null && !known.contains(t.parentKey())) {
                throw new InvalidDirectory("team " + t.key() + " has an unknown parent team " + t.parentKey());
            }
        }

        var result = identityImport.importSnapshot(tenant.slug(), tenant.name(),
                new IdentitySnapshot(snapshotUsers, teams, memberships));

        int disabled = 0;
        if (Boolean.TRUE.equals(directory.disableMissing())) {
            var missing = jdbc.sql("SELECT id, email FROM app_user WHERE tenant_id = ? AND status = 'active'")
                    .param(tenantId).query((rs, n) -> new Object[] {rs.getObject(1, UUID.class), rs.getString(2)})
                    .list();
            for (var m : missing) {
                if (!people.containsKey((String) m[1]) && !Objects.equals(m[0], importedBy)) {
                    users.setStatus(tenantId, (UUID) m[0], "disabled");
                    disabled++;
                }
            }
        }
        return new Result(people.size(), created, directory.teams() == null ? 0 : directory.teams().size(),
                result.memberships(), result.membershipsAdded(), result.membershipsRemoved(), disabled);
    }

    private static Map<String, Person> normalize(List<Person> input) {
        if (input == null || input.isEmpty()) {
            throw new InvalidDirectory("the directory lists nobody");
        }
        if (input.size() > MAX_PEOPLE) {
            throw new InvalidDirectory("at most " + MAX_PEOPLE + " people per import");
        }
        var out = new LinkedHashMap<String, Person>();
        int line = 0;
        for (var p : input) {
            line++;
            String email = p.email() == null ? "" : p.email().strip().toLowerCase(Locale.ROOT);
            if (!EMAIL.matcher(email).matches() || email.length() > 320) {
                throw new InvalidDirectory("person " + line + ": not a valid email address");
            }
            String name = p.name() == null || p.name().isBlank() ? email : p.name().strip();
            String title = p.title() == null || p.title().isBlank() ? null : p.title().strip();
            if (name.length() > 200 || (title != null && title.length() > 200)) {
                throw new InvalidDirectory("person " + line + ": name or title longer than 200 characters");
            }
            var teams = new ArrayList<String>();
            for (String t : p.teams() == null ? List.<String>of() : p.teams()) {
                String key = key(t);
                if (!key.isEmpty() && !teams.contains(key)) {
                    teams.add(key);
                }
            }
            if (out.put(email, new Person(email, name, title, List.copyOf(teams))) != null) {
                throw new InvalidDirectory("person " + line + ": " + email + " is listed twice");
            }
        }
        return out;
    }

    /** Declared teams, plus teams people belong to that weren't declared (named after their key). */
    private static List<IdentitySnapshot.Group> teams(List<Team> declared, Iterable<Person> people) {
        var out = new LinkedHashMap<String, IdentitySnapshot.Group>();
        for (var t : declared == null ? List.<Team>of() : declared) {
            String key = key(t.key());
            if (key.isEmpty()) {
                throw new InvalidDirectory("a team has no key");
            }
            String parent = t.parent() == null || t.parent().isBlank() ? null : key(t.parent());
            String name = t.name() == null || t.name().isBlank() ? key : t.name().strip();
            out.put(key, new IdentitySnapshot.Group(UUID.randomUUID(), key, name, parent, null));
        }
        for (var p : people) {
            for (String key : p.teams()) {
                out.putIfAbsent(key, new IdentitySnapshot.Group(UUID.randomUUID(), key, key, null, null));
            }
        }
        return new ArrayList<>(out.values());
    }

    /** Team keys appear in permissions (g:tenant:key): lower-case letters, digits, '.', '_' and '-'. */
    static String key(String raw) {
        if (raw == null) {
            return "";
        }
        String key = raw.strip().toLowerCase(Locale.ROOT).replace(' ', '-');
        if (key.isEmpty()) {
            return key;
        }
        if (!GROUP_KEY.matcher(key).matches()) {
            throw new InvalidDirectory("team key '" + raw.strip() + "' may only use a-z, 0-9, '.', '_' and '-'");
        }
        return key;
    }

    private Map<String, Object> attributes(String text) {
        // profile attributes are kept as they are; only "title" is set by the import
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = json.readValue(text, Map.class);
            return map == null ? Map.of() : map;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }
}
