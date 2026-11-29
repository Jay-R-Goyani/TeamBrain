package com.teambrain.connectors.fakes;

import static com.teambrain.connectors.fakes.FakeApi.json;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.nio.charset.StandardCharsets;

/** In-memory Confluence Cloud (v1 + v2 endpoints the connector uses), API-token auth. */
public final class FakeConfluence {

    public static final String PREFIX = "/conf";

    public static final class Page {
        public String id;
        public String spaceId;
        public String parentId;
        public String title;
        public String body;
        public int version = 1;
        public String status = "current";
        public Instant modified = Instant.parse("2026-01-01T10:00:00Z");
        public Set<String> restrictedUsers = new TreeSet<>();
        public Set<String> restrictedGroups = new TreeSet<>();
        public boolean restrictionsForbidden;
    }

    public final Map<String, String> spaces = new LinkedHashMap<>(); // id -> key
    public final Map<String, List<Map<String, Object>>> spacePermissions = new LinkedHashMap<>();
    public final Map<String, Page> pages = new LinkedHashMap<>();
    public final Map<String, List<String>> groups = new LinkedHashMap<>(); // id -> member accountIds
    public String email = "bot@kayzen.test";
    public String token = "conf-token";

    public Page page(String id, String spaceId, String parentId, String title) {
        var p = new Page();
        p.id = id;
        p.spaceId = spaceId;
        p.parentId = parentId;
        p.title = title;
        p.body = "<p>" + title + " body</p>";
        pages.put(id, p);
        return p;
    }

    public static Map<String, Object> read(String type, String id) {
        return Map.of("principal", Map.of("type", type, "id", id),
                "operation", Map.of("key", "read", "targetType", "space"));
    }

    /** Deletes a page; like Confluence, its children move up to its parent. */
    public void delete(String id) {
        Page gone = pages.remove(id);
        pages.values().stream().filter(p -> id.equals(p.parentId)).forEach(p -> p.parentId = gone.parentId);
    }

    private List<String> ancestors(Page p) {
        var out = new ArrayList<String>();
        String parent = p.parentId;
        while (parent != null && pages.containsKey(parent)) {
            out.addFirst(parent);
            parent = pages.get(parent).parentId;
        }
        return out;
    }

    public void install(FakeApi api) {
        String auth = "Basic " + Base64.getEncoder().encodeToString((email + ":" + token).getBytes(StandardCharsets.UTF_8));
        FakeApi.Handler denied = r -> json(401, Map.of());
        api.on("GET", PREFIX + "/wiki/rest/api/user/current", r -> !auth.equals(r.header("Authorization")) ? denied.handle(r)
                : json(Map.of("accountId", "bot", "displayName", "Sync Bot")));
        api.on("GET", PREFIX + "/wiki/api/v2/spaces", r -> {
            var out = new ArrayList<Map<String, Object>>();
            spaces.forEach((id, key) -> out.add(Map.of("id", id, "key", key)));
            return json(Map.of("results", out, "_links", Map.of()));
        });
        api.on("GET", PREFIX + "/wiki/api/v2/spaces/*/permissions", r -> json(Map.of("results",
                spacePermissions.getOrDefault(r.wildcards().getFirst(), List.of()), "_links", Map.of())));
        api.on("GET", PREFIX + "/wiki/api/v2/spaces/*/pages", r -> json(Map.of("results", pages.values().stream()
                .filter(p -> p.spaceId.equals(r.wildcards().getFirst()) && p.status.equals("current"))
                .map(p -> Map.of("id", p.id)).toList(), "_links", Map.of())));
        api.on("GET", PREFIX + "/wiki/api/v2/pages/*", r -> {
            Page p = pages.get(r.wildcards().getFirst());
            if (p == null) {
                return json(404, Map.of());
            }
            var m = new LinkedHashMap<String, Object>();
            m.put("id", p.id);
            m.put("status", p.status);
            m.put("title", p.title);
            m.put("spaceId", p.spaceId);
            m.put("parentId", p.parentId);
            m.put("authorId", "author-1");
            m.put("createdAt", "2025-12-01T00:00:00Z");
            m.put("version", Map.of("number", p.version, "createdAt", p.modified.toString()));
            m.put("body", Map.of("storage", Map.of("value", p.body)));
            m.put("_links", Map.of("webui", "/spaces/" + spaces.get(p.spaceId) + "/pages/" + p.id));
            return json(m);
        });
        api.on("GET", PREFIX + "/wiki/api/v2/pages/*/ancestors", r -> json(Map.of("results",
                ancestors(pages.get(r.wildcards().getFirst())).stream().map(id -> Map.of("id", id, "type", "page")).toList())));
        api.on("GET", PREFIX + "/wiki/rest/api/content/search", r -> {
            Instant since = Instant.parse(r.q("cql").replaceAll(".*lastmodified >= \"([^\"]+)\".*", "$1")
                    .replace(' ', 'T') + ":00Z");
            return json(Map.of("results", pages.values().stream().filter(p -> !p.modified.isBefore(since))
                    .map(p -> Map.of("id", p.id, "version", Map.of("when", p.modified.toString()))).toList(),
                    "_links", Map.of()));
        });
        api.on("GET", PREFIX + "/wiki/rest/api/content/*/restriction/byOperation/read", r -> {
            Page p = pages.get(r.wildcards().getFirst());
            if (p.restrictionsForbidden) {
                return json(403, Map.of());
            }
            return json(Map.of("restrictions", Map.of(
                    "user", Map.of("results", p.restrictedUsers.stream()
                            .map(u -> Map.of("accountId", u, "displayName", u, "accountType", "atlassian")).toList()),
                    "group", Map.of("results", p.restrictedGroups.stream().map(g -> Map.of("id", g, "name", g)).toList()))));
        });
        api.on("GET", PREFIX + "/wiki/rest/api/group", r -> json(Map.of("results", groups.keySet().stream()
                .map(g -> Map.of("id", g, "name", "group " + g)).toList(), "size", groups.size())));
        api.on("GET", PREFIX + "/wiki/rest/api/group/*/membersByGroupId", r -> {
            var members = groups.getOrDefault(r.wildcards().getFirst(), List.of());
            return json(Map.of("results", members.stream().map(u -> Map.of("accountId", u, "displayName", u,
                    "email", u + "@kayzen.test", "accountType", "atlassian")).toList(), "size", members.size()));
        });
    }
}
