package com.teambrain.connectors.fakes;

import static com.teambrain.connectors.fakes.FakeApi.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** In-memory Google Drive + Google OAuth token endpoint. */
public final class FakeDrive {

    public static final class File {
        public String id;
        public String name;
        public String mimeType = "application/vnd.google-apps.document";
        public long version = 1;
        public String content = "";
        public boolean trashed;
        public long size = -1;
        public List<Map<String, Object>> permissions = new ArrayList<>();
        public boolean permissionsForbidden;
        /** sent as is instead of the generated timestamp (null = generated) */
        public String modifiedTime;
    }

    public final Map<String, File> files = new LinkedHashMap<>();
    /** Admin Directory: group id -> email, group id -> members ({id, email, type USER|GROUP|CUSTOMER, status}) */
    public final Map<String, String> groups = new LinkedHashMap<>();
    public final Map<String, List<Map<String, Object>>> groupMembers = new LinkedHashMap<>();
    /** the connected account isn't a Workspace admin (or didn't grant the directory scope) */
    public boolean directoryForbidden;
    // each change is a file id; null file = removed
    public final List<Map<String, Object>> changes = new ArrayList<>();
    public String accessToken = "at-1";
    public String refreshToken = "rt-1";
    public long expiresIn = 3600;
    public boolean refreshRevoked;
    public final AtomicInteger rateLimitNext = new AtomicInteger();
    public final AtomicInteger quotaNext = new AtomicInteger();
    public final AtomicInteger failNext = new AtomicInteger();
    /** every API call takes this long (to test timeouts) */
    public volatile long delayMillis;
    // >= 0: that many file listings succeed, then every listing returns 503
    public final AtomicInteger listingsBeforeOutage = new AtomicInteger(-1);
    private final AtomicInteger tokens = new AtomicInteger(1);

    public File file(String id, String name) {
        var f = new File();
        f.id = id;
        f.name = name;
        files.put(id, f);
        return f;
    }

    public static Map<String, Object> user(String id, String email) {
        return Map.of("id", id, "type", "user", "role", "reader", "emailAddress", email, "displayName", email);
    }

    public static Map<String, Object> group(String id, String email) {
        return Map.of("id", id, "type", "group", "role", "reader", "emailAddress", email);
    }

    public static Map<String, Object> domain(String domain, boolean discoverable) {
        return Map.of("id", "d-" + domain, "type", "domain", "role", "reader", "domain", domain,
                "allowFileDiscovery", discoverable);
    }

    public static Map<String, Object> anyone(boolean discoverable) {
        return Map.of("id", "anyoneWithLink", "type", "anyone", "role", "reader", "allowFileDiscovery", discoverable);
    }

    public static Map<String, Object> member(String id, String email) {
        return Map.of("id", id, "email", email, "type", "USER", "status", "ACTIVE");
    }

    public static Map<String, Object> memberGroup(String id) {
        return Map.of("id", id, "type", "GROUP");
    }

    /** Records a change for the file (after you modified it). */
    public void changed(String id) {
        changes.add(Map.of("fileId", id));
    }

    public void removed(String id) {
        files.remove(id);
        changes.add(Map.of("fileId", id, "removed", true));
    }

    private Map<String, Object> meta(File f) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", f.id);
        m.put("name", f.name);
        m.put("mimeType", f.mimeType);
        m.put("version", String.valueOf(f.version));
        m.put("modifiedTime", f.modifiedTime != null ? f.modifiedTime : "2026-01-0" + Math.min(9, f.version) + "T10:00:00Z");
        m.put("createdTime", "2026-01-01T09:00:00Z");
        m.put("trashed", f.trashed);
        m.put("parents", List.of("root"));
        m.put("owners", List.of(Map.of("emailAddress", "owner@kayzen.test", "permissionId", "p-owner")));
        m.put("webViewLink", "https://docs.google.com/d/" + f.id);
        if (f.size >= 0) {
            m.put("size", String.valueOf(f.size));
        }
        return m;
    }

    public void install(FakeApi api) {
        api.on("POST", "/google/token", r -> {
            if ("refresh_token".equals(r.q("grant_type"))) {
                if (refreshRevoked || !refreshToken.equals(r.q("refresh_token"))) {
                    return json(400, Map.of("error", "invalid_grant"));
                }
            } else if (!"authorization_code".equals(r.q("grant_type")) || !"good-code".equals(r.q("code"))) {
                return json(400, Map.of("error", "invalid_grant"));
            }
            accessToken = "at-" + tokens.incrementAndGet();
            return json(Map.of("access_token", accessToken, "refresh_token", refreshToken, "expires_in", expiresIn,
                    "token_type", "Bearer"));
        });
        api.on("GET", "/google/drive/v3/about", r -> guarded(r, () -> json(Map.of("user", Map.of("emailAddress", "svc@kayzen.test", "displayName", "Svc")))));
        api.on("GET", "/google/drive/v3/changes/startPageToken", r -> guarded(r, () -> json(Map.of("startPageToken", String.valueOf(changes.size())))));
        api.on("GET", "/google/drive/v3/files", r -> {
            var g = guard(r);
            if (g != null) {
                return g;
            }
            if (listingsBeforeOutage.get() == 0) {
                return json(503, Map.of("error", "outage"));
            }
            listingsBeforeOutage.decrementAndGet();
            int size = Integer.parseInt(r.q("pageSize"));
            int offset = r.q("pageToken") == null ? 0 : Integer.parseInt(r.q("pageToken"));
            var live = files.values().stream().filter(f -> !f.trashed).toList();
            var page = live.subList(Math.min(offset, live.size()), Math.min(offset + size, live.size()));
            var body = new LinkedHashMap<String, Object>();
            body.put("files", page.stream().map(this::meta).toList());
            if (offset + size < live.size()) {
                body.put("nextPageToken", String.valueOf(offset + size));
            }
            return json(body);
        });
        api.on("GET", "/google/drive/v3/changes", r -> {
            var g = guard(r);
            if (g != null) {
                return g;
            }
            if (!r.q("pageToken").matches("\\d+")) {
                return json(404, Map.of("error", Map.of("message", "invalid page token")));
            }
            int from = Integer.parseInt(r.q("pageToken"));
            int size = Integer.parseInt(r.q("pageSize"));
            int to = Math.min(changes.size(), from + size);
            var out = new ArrayList<Map<String, Object>>();
            for (var c : changes.subList(Math.min(from, changes.size()), to)) {
                var m = new LinkedHashMap<String, Object>();
                m.put("changeType", "file");
                m.put("fileId", c.get("fileId"));
                File f = files.get((String) c.get("fileId"));
                if (Boolean.TRUE.equals(c.get("removed")) || f == null) {
                    m.put("removed", true);
                } else {
                    m.put("removed", false);
                    m.put("file", meta(f));
                }
                out.add(m);
            }
            var body = new LinkedHashMap<String, Object>();
            body.put("changes", out);
            if (to < changes.size()) {
                body.put("nextPageToken", String.valueOf(to));
            } else {
                body.put("newStartPageToken", String.valueOf(changes.size()));
            }
            return json(body);
        });
        api.on("GET", "/google/drive/v3/files/*/permissions", r -> {
            var g = guard(r);
            if (g != null) {
                return g;
            }
            File f = files.get(r.wildcards().getFirst());
            if (f == null) {
                return json(404, Map.of());
            }
            if (f.permissionsForbidden) {
                return json(403, Map.of("error", Map.of("errors", List.of(Map.of("reason", "insufficientFilePermissions")))));
            }
            return json(Map.of("permissions", f.permissions));
        });
        api.on("GET", "/google/admin/directory/v1/groups", r -> guarded(r, () -> directoryForbidden
                ? json(403, Map.of("error", Map.of("code", 403, "message", "Not Authorized to access this resource/api")))
                : json(Map.of("groups", groups.entrySet().stream().map(e -> Map.of("id", e.getKey(), "email", e.getValue()))
                        .toList()))));
        api.on("GET", "/google/admin/directory/v1/groups/*/members", r -> guarded(r, () -> directoryForbidden
                ? json(403, Map.of())
                : json(Map.of("members", groupMembers.getOrDefault(r.wildcards().getFirst(), List.of())))));
        api.on("GET", "/google/drive/v3/files/*/export", r -> {
            File f = files.get(r.wildcards().getFirst());
            return guarded(r, () -> FakeApi.text(200, f.content, Map.of("Content-Type", "text/plain")));
        });
        api.on("GET", "/google/drive/v3/files/*", r -> {
            File f = files.get(r.wildcards().getFirst());
            if (f == null) {
                return guarded(r, () -> json(404, Map.of("error", Map.of("code", 404, "message", "File not found"))));
            }
            if (!"media".equals(r.q("alt"))) {
                // files.get metadata (the late permission check asks for id, trashed, driveId)
                return guarded(r, () -> json(meta(f)));
            }
            return guarded(r, () -> FakeApi.text(200, f.content, Map.of("Content-Type", f.mimeType)));
        });
    }

    private FakeApi.Response guarded(FakeApi.Request r, Supplier<FakeApi.Response> ok) {
        var g = guard(r);
        return g != null ? g : ok.get();
    }

    // auth + injected failures shared by every API route
    private FakeApi.Response guard(FakeApi.Request r) {
        if (delayMillis > 0) {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (!("Bearer " + accessToken).equals(r.header("Authorization"))) {
            return json(401, Map.of("error", "invalid token"));
        }
        if (rateLimitNext.get() > 0 && rateLimitNext.decrementAndGet() >= 0) {
            return FakeApi.text(429, "{}", Map.of("Retry-After", "0", "Content-Type", "application/json"));
        }
        if (quotaNext.get() > 0 && quotaNext.decrementAndGet() >= 0) {
            return json(403, Map.of("error", Map.of("errors", List.of(Map.of("reason", "userRateLimitExceeded")))));
        }
        if (failNext.get() > 0 && failNext.decrementAndGet() >= 0) {
            return json(503, Map.of("error", "backend"));
        }
        return null;
    }
}
