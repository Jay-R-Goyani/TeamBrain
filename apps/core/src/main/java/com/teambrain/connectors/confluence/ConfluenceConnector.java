package com.teambrain.connectors.confluence;

import com.teambrain.connectors.atlassian.AtlassianClient;
import com.teambrain.connectors.atlassian.AtlassianSites;
import com.teambrain.connectors.http.SourceHttp;
import com.teambrain.connectors.spi.ConnectionTest;
import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorException;
import com.teambrain.connectors.spi.Credentials;
import com.teambrain.connectors.spi.DeletedDocument;
import com.teambrain.connectors.spi.SourceDocument;
import com.teambrain.connectors.spi.SourcePermissions;
import com.teambrain.connectors.spi.SyncContext;
import com.teambrain.connectors.spi.SyncCursor;
import com.teambrain.connectors.spi.SyncPage;
import com.teambrain.connectors.support.Grants;
import com.teambrain.connectors.support.Malformed;
import com.teambrain.connectors.support.Html;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.SourceIdentityBatch;
import com.teambrain.permissions.Acl;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/*
 * Each run: webhook hints first (re-check those pages), then groups + members, then pages
 * changed since the last run (CQL on lastmodified). Reconcile walks every page of every space.
 *
 * Who can see a page = space "read" permission AND the read restrictions on the page AND on each
 * ancestor (Confluence inherits view restrictions). See Grants.intersect for how that's stored.
 * Restriction edits don't bump the page version, so they're picked up by reconcile or webhooks.
 */
class ConfluenceConnector implements Connector {

    private static final Logger log = LoggerFactory.getLogger(ConfluenceConnector.class);

    private static final DateTimeFormatter CQL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC);

    private final ConnectorDefinition def;
    private final AtlassianSites sites;
    private final Credentials credentials;
    private final SourceHttp http;
    private final String gateway;
    private final SourceIdentities identities;
    private final JsonMapper json;
    private final String site;
    private final List<String> spaceKeys;
    private final int pageSize;
    private AtlassianClient client;
    private final Map<String, Grants> spaceGrants = new HashMap<>();
    private final Map<String, Grants> restrictions = new HashMap<>();
    private Identities found = new Identities();

    /*
     * phase: hints | identities | pages | reconcile
     * since/highWater: CQL window for incremental; spaces/spaceIndex/next: paging state
     */
    record Cursor(String phase, String since, String highWater, String next, List<String> spaces, int spaceIndex,
            UUID run) {
    }

    @SuppressWarnings("unchecked")
    ConfluenceConnector(ConnectorDefinition def, Credentials credentials, SourceHttp http, String gateway,
            AtlassianSites sites, SourceIdentities identities, JsonMapper json) {
        this.sites = sites;
        this.def = def;
        this.credentials = credentials;
        this.http = http;
        this.gateway = gateway;
        this.identities = identities;
        this.json = json;
        this.site = def.requireString("siteUrl").replaceAll("/+$", "");
        this.spaceKeys = (List<String>) def.config().getOrDefault("spaces", List.of());
        this.pageSize = def.intOr("pageSize", 50);
    }

    private AtlassianClient client() throws ConnectorException {
        if (client == null) {
            client = AtlassianClient.create(def, credentials, http, gateway, "confluence", sites);
        }
        return client;
    }

    @Override
    public ConnectionTest testConnection() throws ConnectorException {
        JsonNode spaces = client().get("/wiki/api/v2/spaces?limit=1");
        JsonNode user = client().get("/wiki/rest/api/user/current");
        return ConnectionTest.ok("connected as " + user.path("displayName").asString(""),
                Map.of("accountId", user.path("accountId").asString(""), "canListSpaces", spaces.has("results")));
    }

    @Override
    public SyncPage fetch(SyncCursor syncCursor, SyncContext ctx) throws ConnectorException {
        Cursor c = syncCursor.isStart() ? null : json.readValue(syncCursor.value(), Cursor.class);
        String since = c == null ? null : c.since();
        boolean newRun = c == null || !ctx.runId().equals(c.run());

        if (newRun && !ctx.hints().isEmpty()) {
            return hints(ctx, new Cursor("identities", since, null, null, null, 0, ctx.runId()));
        }
        if (newRun || "identities".equals(c.phase())) {
            var batch = loadIdentities();
            String phase = ctx.reconcile() ? "reconcile" : "pages";
            var next = new Cursor(phase, since, since, null, ctx.reconcile() ? spaceIds() : null, 0, ctx.runId());
            var page = new SyncPage(List.of(), List.of(), cursor(next), true).withIdentities(batch);
            return ctx.reconcile() ? page.withSweeps(List.of(SyncPage.SweepScope.everything())) : page;
        }
        return ctx.reconcile() ? reconcilePage(c, ctx) : changedPages(c, ctx);
    }

    private SyncPage hints(SyncContext ctx, Cursor next) throws ConnectorException {
        var docs = new ArrayList<SourceDocument>();
        var deletions = new ArrayList<DeletedDocument>();
        var skipped = new ArrayList<String>();
        for (String id : ctx.hints()) {
            try {
                var doc = page(id, ctx);
                if (doc == null) {
                    deletions.add(DeletedDocument.unknownVersion(id));
                } else {
                    docs.add(doc);
                }
            } catch (SourceHttp.NotFound e) {
                deletions.add(DeletedDocument.unknownVersion(id));
            } catch (RuntimeException e) {
                Malformed.skip(log, ConfluenceConnectorFactory.TYPE, id, e, skipped);
            }
        }
        return new SyncPage(docs, deletions, cursor(next), true).withIdentities(found.drain()).withSkipped(skipped);
    }

    private SyncPage changedPages(Cursor c, SyncContext ctx) throws ConnectorException {
        JsonNode result;
        if (c.next() != null) {
            result = client().next(c.next());
        } else {
            // CQL compares in minutes and in the user's time zone: query a day back and skip what we've seen
            Instant from = c.since() == null ? Instant.EPOCH : Instant.parse(c.since()).minus(1, ChronoUnit.DAYS);
            String cql = "type=page AND lastmodified >= \"" + CQL_TIME.format(from) + "\""
                    + (spaceKeys.isEmpty() ? "" : " AND space in (" + String.join(",", spaceKeys.stream()
                            .map(k -> "\"" + k + "\"").toList()) + ")")
                    + " ORDER BY lastmodified ASC";
            result = client().get("/wiki/rest/api/content/search?limit=" + pageSize + "&expand=version&cql="
                    + SourceHttp.enc(cql));
        }
        var docs = new ArrayList<SourceDocument>();
        var deletions = new ArrayList<DeletedDocument>();
        String highWater = c.highWater();
        var skipped = new ArrayList<String>();
        for (JsonNode r : result.path("results")) {
            Instant when = null;
            try {
                when = instant(r.path("version").path("when").asString(null));
                if (when != null && c.since() != null && when.isBefore(Instant.parse(c.since()))) {
                    continue;
                }
                var doc = page(r.path("id").asString(), ctx);
                if (doc == null) {
                    deletions.add(DeletedDocument.unknownVersion(r.path("id").asString()));
                } else {
                    docs.add(doc);
                }
            } catch (SourceHttp.NotFound e) {
                deletions.add(DeletedDocument.unknownVersion(r.path("id").asString()));
            } catch (RuntimeException e) {
                // one page with malformed data is skipped, not the batch
                Malformed.skip(log, ConfluenceConnectorFactory.TYPE, r.path("id").asString(null), e, skipped);
                continue;
            }
            if (when != null && (highWater == null || when.isAfter(Instant.parse(highWater)))) {
                highWater = when.toString();
            }
        }
        String next = result.path("_links").path("next").asString(null);
        Cursor cursor = next != null
                ? new Cursor("pages", c.since(), highWater, next, null, 0, c.run())
                : new Cursor("done", highWater, highWater, null, null, 0, c.run());
        return new SyncPage(docs, deletions, cursor(cursor), next != null).withIdentities(found.drain())
                .withSkipped(skipped);
    }

    private SyncPage reconcilePage(Cursor c, SyncContext ctx) throws ConnectorException {
        List<String> spaces = c.spaces();
        if (c.spaceIndex() >= spaces.size()) {
            return SyncPage.empty(cursor(new Cursor("done", c.since(), c.highWater(), null, null, 0, c.run())));
        }
        String spaceId = spaces.get(c.spaceIndex());
        JsonNode result = c.next() != null ? client().next(c.next())
                : client().get("/wiki/api/v2/spaces/" + spaceId + "/pages?status=current&limit=" + pageSize);
        var docs = new ArrayList<SourceDocument>();
        var skipped = new ArrayList<String>();
        for (JsonNode r : result.path("results")) {
            try {
                var doc = page(r.path("id").asString(), ctx);
                if (doc != null) {
                    docs.add(doc);
                }
            } catch (SourceHttp.NotFound ignored) {
                // gone between listing and reading; the sweep will delete it
            } catch (RuntimeException e) {
                // still exists, just unreadable: counted as seen, so the sweep keeps the stored copy
                Malformed.skip(log, ConfluenceConnectorFactory.TYPE, r.path("id").asString(null), e, skipped);
            }
        }
        String next = result.path("_links").path("next").asString(null);
        Cursor cursor = next != null
                ? new Cursor("reconcile", c.since(), c.highWater(), next, spaces, c.spaceIndex(), c.run())
                : new Cursor("reconcile", c.since(), c.highWater(), null, spaces, c.spaceIndex() + 1, c.run());
        boolean more = next != null || c.spaceIndex() + 1 < spaces.size();
        return new SyncPage(docs, List.of(), cursor(cursor), more).withIdentities(found.drain())
                .withSkipped(skipped);
    }

    @Override
    public boolean checksPermissions() {
        return true;
    }

    @Override
    public SourcePermissions currentPermissions(String externalId, SyncContext ctx) throws ConnectorException {
        try {
            return SourcePermissions.of(page(externalId, ctx));
        } catch (SourceHttp.NotFound e) {
            return SourcePermissions.gone();
        } catch (SourceHttp.Forbidden e) {
            return new SourcePermissions(true, Acl.nobody(), false, "Confluence refused to show this page");
        }
    }

    /** The page as a document, or null if it's trashed/archived (= deleted for us). */
    private SourceDocument page(String id, SyncContext ctx) throws ConnectorException {
        JsonNode p = client().get("/wiki/api/v2/pages/" + id + "?body-format=storage");
        if (!"current".equals(p.path("status").asString("current"))) {
            return null;
        }
        String spaceId = p.path("spaceId").asString();
        if (!spaceKeys.isEmpty() && !spaceIds().contains(spaceId)) {
            return null;
        }
        var ancestors = new ArrayList<String>();
        for (JsonNode a : client().get("/wiki/api/v2/pages/" + id + "/ancestors?limit=250").path("results")) {
            ancestors.add(a.path("id").asString());
        }
        var sets = new ArrayList<Grants>();
        sets.add(space(spaceId));
        for (String pageId : concat(ancestors, id)) {
            Grants r = restriction(pageId);
            if (r != null) {
                sets.add(r);
            }
        }
        var resolved = Grants.intersect(sets, ctx.tenantSlug(), ConfluenceConnectorFactory.TYPE,
                group -> identities.userMembers(def.tenantId(), ConfluenceConnectorFactory.TYPE, group));

        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("spaceId", spaceId);
        metadata.put("parentId", p.path("parentId").asString(""));
        metadata.put("ancestors", ancestors);
        metadata.put("authorId", p.path("authorId").asString(""));
        metadata.put("createdAt", p.path("createdAt").asString(""));
        if (resolved.note() != null) {
            metadata.put("permissionNote", resolved.note());
        }
        String text = Html.toText(p.path("body").path("storage").path("value").asString(""));
        var doc = new SourceDocument(id, p.path("version").path("number").asLong(), p.path("title").asString(),
                site + "/wiki" + p.path("_links").path("webui").asString(""), "page",
                instant(p.path("version").path("createdAt").asString(null)), metadata, resolved.acl(),
                text.getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8");
        return resolved.complete() ? doc : doc.withIncompletePermissions(resolved.note());
    }

    private Grants space(String spaceId) throws ConnectorException {
        var cached = spaceGrants.get(spaceId);
        if (cached != null) {
            return cached;
        }
        var g = Grants.builder();
        try {
            JsonNode page = client().get("/wiki/api/v2/spaces/" + spaceId + "/permissions?limit=250");
            while (true) {
                for (JsonNode perm : page.path("results")) {
                    var op = perm.path("operation");
                    if (!"read".equals(op.path("key").asString()) || !"space".equals(op.path("targetType").asString())) {
                        continue;
                    }
                    String pid = perm.path("principal").path("id").asString();
                    switch (perm.path("principal").path("type").asString("")) {
                        case "user" -> g.user(pid);
                        case "group" -> g.group(pid);
                        // space roles can't be expanded through this API: name them, grant nobody
                        case "role" -> g.opaque("role:" + pid);
                        default -> g.incomplete("unknown space principal type");
                    }
                }
                String next = page.path("_links").path("next").asString(null);
                if (next == null) {
                    break;
                }
                page = client().next(next);
            }
        } catch (SourceHttp.Forbidden e) {
            g.incomplete("not allowed to read space " + spaceId + " permissions");
        }
        Grants built = g.build();
        spaceGrants.put(spaceId, built);
        return built;
    }

    /** Read restrictions on one page, or null if it has none. */
    private Grants restriction(String pageId) throws ConnectorException {
        if (restrictions.containsKey(pageId)) {
            return restrictions.get(pageId);
        }
        Grants result;
        try {
            JsonNode r = client().get("/wiki/rest/api/content/" + pageId
                    + "/restriction/byOperation/read?expand=restrictions.user,restrictions.group");
            var users = r.path("restrictions").path("user").path("results");
            var groups = r.path("restrictions").path("group").path("results");
            if (users.isEmpty() && groups.isEmpty()) {
                result = null;
            } else {
                var g = Grants.builder();
                for (JsonNode u : users) {
                    g.user(u.path("accountId").asString());
                    found.user(u);
                }
                for (JsonNode grp : groups) {
                    g.group(grp.path("id").asString());
                }
                result = g.build();
            }
        } catch (SourceHttp.Forbidden e) {
            result = Grants.builder().incomplete("not allowed to read restrictions of page " + pageId).build();
        }
        restrictions.put(pageId, result);
        return result;
    }

    private List<String> spaceIdsCache;

    private List<String> spaceIds() throws ConnectorException {
        if (spaceIdsCache != null) {
            return spaceIdsCache;
        }
        var ids = new ArrayList<String>();
        String url = "/wiki/api/v2/spaces?limit=250" + (spaceKeys.isEmpty() ? ""
                : "&keys=" + SourceHttp.enc(String.join(",", spaceKeys)));
        JsonNode page = client().get(url);
        while (true) {
            page.path("results").forEach(s -> ids.add(s.path("id").asString()));
            String next = page.path("_links").path("next").asString(null);
            if (next == null) {
                break;
            }
            page = client().next(next);
        }
        spaceIdsCache = ids;
        return ids;
    }

    private SourceIdentityBatch loadIdentities() throws ConnectorException {
        var groups = new ArrayList<SourceIdentityBatch.Group>();
        var members = new ArrayList<SourceIdentityBatch.GroupMembers>();
        int start = 0;
        while (true) {
            JsonNode page = client().get("/wiki/rest/api/group?limit=200&start=" + start);
            for (JsonNode g : page.path("results")) {
                String gid = g.path("id").asString();
                groups.add(new SourceIdentityBatch.Group(gid, g.path("name").asString(), Map.of()));
                var list = new ArrayList<SourceIdentityBatch.Member>();
                int mstart = 0;
                while (true) {
                    JsonNode mp = client().get("/wiki/rest/api/group/" + gid + "/membersByGroupId?limit=200&start=" + mstart);
                    for (JsonNode u : mp.path("results")) {
                        list.add(SourceIdentityBatch.Member.user(u.path("accountId").asString()));
                        found.user(u);
                    }
                    if (mp.path("size").asInt() < 200) {
                        break;
                    }
                    mstart += 200;
                }
                members.add(new SourceIdentityBatch.GroupMembers(gid, list));
            }
            if (page.path("size").asInt() < 200) {
                break;
            }
            start += 200;
        }
        var users = found.drain();
        return new SourceIdentityBatch(users.users(), groups, members);
    }

    private SyncCursor cursor(Cursor c) {
        return new SyncCursor(json.writeValueAsString(c));
    }

    private static Instant instant(String s) {
        return s == null ? null : Instant.parse(s);
    }

    private static List<String> concat(List<String> list, String last) {
        var out = new ArrayList<>(list);
        out.add(last);
        return out;
    }

    // Atlassian users seen while reading; emails are often hidden by profile visibility settings
    private static final class Identities {
        private Map<String, SourceIdentityBatch.User> users = new LinkedHashMap<>();

        void user(JsonNode u) {
            String id = u.path("accountId").asString(null);
            if (id == null) {
                return;
            }
            String email = u.path("email").asString(null);
            boolean active = !"app".equals(u.path("accountType").asString("atlassian"));
            users.put(id, new SourceIdentityBatch.User(id, email == null || email.isBlank() ? null : email,
                    // customer (service desk) and app accounts can carry addresses nobody verified
                    email != null && !email.isBlank() && "atlassian".equals(u.path("accountType").asString("")),
                    u.path("displayName").asString(null), active,
                    Map.of("accountType", u.path("accountType").asString(""))));
        }

        SourceIdentityBatch drain() {
            var batch = new SourceIdentityBatch(List.copyOf(users.values()), List.of(), List.of());
            users = new LinkedHashMap<>();
            return batch;
        }
    }
}
