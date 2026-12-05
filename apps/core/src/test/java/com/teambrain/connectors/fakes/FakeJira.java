package com.teambrain.connectors.fakes;

import static com.teambrain.connectors.fakes.FakeApi.json;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

/** In-memory Jira Cloud REST v3 (the endpoints the connector calls), API-token auth. */
public final class FakeJira {

    public static final String PREFIX = "/jira";
    private static final DateTimeFormatter JIRA = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ")
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter JQL = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm").withZone(ZoneOffset.UTC);

    public static final class Issue {
        public String id;
        public String key;
        public String project;
        public String summary;
        public String description = "Steps to reproduce";
        public Instant updated = Instant.parse("2026-01-01T10:00:00Z");
        public String securityLevel;
        public String reporter = "u-rep";
        public String assignee;
        public List<Map<String, Object>> comments = new ArrayList<>();
        public List<String> labels = new ArrayList<>(List.of("backend"));
        /** for created issues: the fields as POSTed */
        public Map<String, Object> created;
    }

    /** issues created through POST /issue, in order */
    public final List<Issue> createdIssues = new ArrayList<>();
    /** the create call fails with this status (e.g. 403: the account may not create issues); 0 = succeeds */
    public int createFailsWith;
    /** the create call rejects a priority field (as projects without it on their screen do) */
    public boolean rejectPriority;

    public final Map<String, Issue> issues = new LinkedHashMap<>();
    public final Map<String, List<Map<String, Object>>> browseHolders = new LinkedHashMap<>(); // project -> holders
    public final Map<String, List<Map<String, Object>>> roleActors = new LinkedHashMap<>(); // roleId -> actors
    public final Map<String, List<Map<String, Object>>> levelHolders = new LinkedHashMap<>();
    public final Map<String, List<String>> groups = new LinkedHashMap<>();
    public final Set<String> schemeForbidden = new TreeSet<>();
    public final AtomicInteger rateLimitNext = new AtomicInteger();
    public String email = "bot@kayzen.test";
    public String token = "jira-token";

    public Issue issue(String id, String key, String project, String summary) {
        var i = new Issue();
        i.id = id;
        i.key = key;
        i.project = project;
        i.summary = summary;
        issues.put(id, i);
        return i;
    }

    public static Map<String, Object> holder(String type, String value) {
        var h = new LinkedHashMap<String, Object>();
        h.put("type", type);
        if (value != null) {
            h.put("parameter", value);
            h.put("value", value);
        }
        return h;
    }

    private Map<String, Object> render(Issue i) {
        var f = new LinkedHashMap<String, Object>();
        f.put("summary", i.summary);
        f.put("description", Map.of("type", "doc", "content", List.of(Map.of("type", "paragraph",
                "content", List.of(Map.of("type", "text", "text", i.description))))));
        f.put("status", Map.of("name", "In Progress"));
        f.put("project", Map.of("key", i.project));
        f.put("issuetype", Map.of("name", "Bug"));
        f.put("labels", i.labels);
        f.put("reporter", Map.of("accountId", i.reporter, "displayName", "Reporter", "active", true));
        if (i.assignee != null) {
            f.put("assignee", Map.of("accountId", i.assignee, "displayName", "Assignee", "active", true));
        }
        f.put("created", "2025-12-01T09:00:00.000+0000");
        f.put("updated", JIRA.format(i.updated));
        if (i.securityLevel != null) {
            f.put("security", Map.of("id", i.securityLevel, "name", "Level " + i.securityLevel));
        }
        f.put("comment", Map.of("comments", i.comments));
        return Map.of("id", i.id, "key", i.key, "fields", f);
    }

    public static Map<String, Object> comment(String author, String text, String visibleToRole) {
        var c = new LinkedHashMap<String, Object>();
        c.put("author", Map.of("displayName", author));
        c.put("body", Map.of("type", "doc", "content", List.of(Map.of("type", "paragraph",
                "content", List.of(Map.of("type", "text", "text", text))))));
        if (visibleToRole != null) {
            c.put("visibility", Map.of("type", "role", "value", visibleToRole));
        }
        return c;
    }

    public void install(FakeApi api) {
        String auth = "Basic " + Base64.getEncoder().encodeToString((email + ":" + token).getBytes(StandardCharsets.UTF_8));
        api.on("GET", PREFIX + "/rest/api/3/myself", r -> {
            var denied = check(r, auth);
            return denied != null ? denied : json(Map.of("accountId", "bot", "displayName", "Jira Bot"));
        });
        api.on("GET", PREFIX + "/rest/api/3/search/jql", r -> {
            var denied = check(r, auth);
            if (denied != null) {
                return denied;
            }
            String jql = r.q("jql");
            Instant since = jql.contains("updated >=")
                    ? Instant.from(JQL.parse(jql.replaceAll(".*updated >= \"([^\"]+)\".*", "$1"))) : Instant.EPOCH;
            String label = jql.matches(".*labels = \"[^\"]+\".*") ? jql.replaceAll(".*labels = \"([^\"]+)\".*", "$1") : null;
            var matching = issues.values().stream().filter(i -> !i.updated.isBefore(since))
                    .filter(i -> label == null || i.labels.contains(label))
                    .sorted((a, b) -> a.updated.compareTo(b.updated)).toList();
            int size = Integer.parseInt(r.q("maxResults"));
            int offset = r.q("nextPageToken") == null ? 0 : Integer.parseInt(r.q("nextPageToken"));
            var page = matching.subList(Math.min(offset, matching.size()), Math.min(offset + size, matching.size()));
            var body = new LinkedHashMap<String, Object>();
            body.put("issues", page.stream().map(this::render).toList());
            boolean last = offset + size >= matching.size();
            body.put("isLast", last);
            if (!last) {
                body.put("nextPageToken", String.valueOf(offset + size));
            }
            return json(body);
        });
        api.on("POST", PREFIX + "/rest/api/3/issue", r -> {
            var denied = check(r, auth);
            if (denied != null) {
                return denied;
            }
            if (createFailsWith > 0) {
                return json(createFailsWith, Map.of("errorMessages", List.of("You do not have permission to create issues")));
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> fields = (Map<String, Object>) tools.jackson.databind.json.JsonMapper.builder().build()
                    .readValue(r.body(), Map.class).get("fields");
            if (rejectPriority && fields.containsKey("priority")) {
                return json(400, Map.of("errors", Map.of("priority", "Field 'priority' cannot be set.")));
            }
            @SuppressWarnings("unchecked")
            String project = (String) ((Map<String, Object>) fields.get("project")).get("key");
            String id = String.valueOf(20_000 + createdIssues.size());
            var i = issue(id, project + "-" + (100 + createdIssues.size()), project, (String) fields.get("summary"));
            @SuppressWarnings("unchecked")
            var labels = (List<String>) fields.get("labels");
            i.labels = new ArrayList<>(labels);
            i.created = fields;
            createdIssues.add(i);
            return json(201, Map.of("id", id, "key", i.key));
        });
        api.on("GET", PREFIX + "/rest/api/3/project/*", r -> json(Map.of("key", r.wildcards().getFirst(),
                "lead", Map.of("accountId", "u-lead", "displayName", "Lead"))));
        api.on("GET", PREFIX + "/rest/api/3/project/*/permissionscheme", r ->
                schemeForbidden.contains(r.wildcards().getFirst()) ? json(403, Map.of())
                        : json(Map.of("id", r.wildcards().getFirst())));
        api.on("GET", PREFIX + "/rest/api/3/permissionscheme/*", r -> json(Map.of("permissions",
                browseHolders.getOrDefault(r.wildcards().getFirst(), List.of()).stream()
                        .map(h -> Map.of("permission", "BROWSE_PROJECTS", "holder", h)).toList())));
        api.on("GET", PREFIX + "/rest/api/3/project/*/role/*", r -> json(Map.of("actors",
                roleActors.getOrDefault(r.wildcards().get(1), List.of()))));
        api.on("GET", PREFIX + "/rest/api/3/issuesecurityschemes/level/member", r -> json(Map.of("values",
                levelHolders.getOrDefault(r.q("levelId"), List.of()).stream().map(h -> Map.of("holder", h)).toList(),
                "isLast", true)));
        api.on("GET", PREFIX + "/rest/api/3/group/member", r -> json(Map.of("values",
                groups.getOrDefault(r.q("groupId"), List.of()).stream().map(u -> Map.of("accountId", u,
                        "emailAddress", u + "@kayzen.test", "displayName", u, "active", true, "accountType", "atlassian")).toList(),
                "isLast", true)));
        api.on("GET", PREFIX + "/rest/api/3/issue/*", r -> {
            Issue i = issues.get(r.wildcards().getFirst());
            return i == null ? json(404, Map.of()) : json(render(i));
        });
    }

    private FakeApi.Response check(FakeApi.Request r, String auth) {
        if (!auth.equals(r.header("Authorization"))) {
            return json(401, Map.of());
        }
        if (rateLimitNext.get() > 0 && rateLimitNext.decrementAndGet() >= 0) {
            return FakeApi.text(429, "{}", Map.of("Retry-After", "0", "Content-Type", "application/json"));
        }
        return null;
    }
}
