package com.teambrain.connectors.jira;

import com.teambrain.connectors.atlassian.AtlassianClient;
import com.teambrain.connectors.atlassian.AtlassianSites;
import com.teambrain.connectors.http.SourceHttp;
import com.teambrain.connectors.spi.ConnectionTest;
import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorException;
import com.teambrain.connectors.spi.Credentials;
import com.teambrain.connectors.spi.DeletedDocument;
import com.teambrain.connectors.spi.IssueWriter;
import com.teambrain.connectors.spi.SourceDocument;
import com.teambrain.connectors.spi.SourcePermissions;
import com.teambrain.connectors.spi.SyncContext;
import com.teambrain.connectors.spi.SyncCursor;
import com.teambrain.connectors.spi.SyncPage;
import com.teambrain.connectors.support.Grants;
import com.teambrain.connectors.support.Malformed;
import com.teambrain.identity.SourceIdentityBatch;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/*
 * Issues via the enhanced JQL search (updated since the last run; everything on reconcile).
 *
 * Who can see an issue = holders of BROWSE_PROJECTS in its project's permission scheme, and, if the
 * issue has a security level, also the level's members. Holders can be users, groups, project
 * roles, reporter/assignee/project lead, "anyone", or an application role (any licensed user).
 * Application roles only become tenant-wide if config.applicationRoleAccess = "tenant".
 */
class JiraConnector implements Connector, IssueWriter {

    private static final Logger log = LoggerFactory.getLogger(JiraConnector.class);

    private static final DateTimeFormatter JQL_TIME = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter JIRA_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ");
    private static final String FIELDS = "summary,description,status,project,issuetype,priority,labels,assignee,"
            + "reporter,created,updated,resolutiondate,security,comment";

    private final ConnectorDefinition def;
    private final AtlassianSites sites;
    private final Credentials credentials;
    private final SourceHttp http;
    private final String gateway;
    private final JsonMapper json;
    private final String site;
    private final List<String> projects;
    private final boolean appRoleIsTenant;
    private final boolean includeComments;
    private final int pageSize;
    private AtlassianClient client;
    private final Map<String, Access> projectAccess = new HashMap<>();
    private final Map<String, Access> levelAccess = new HashMap<>();
    private final Set<String> groupsSeen = new HashSet<>();
    // members read from Jira during this run; empty Optional = not allowed to read them
    private final Map<String, Optional<Set<String>>> members = new HashMap<>();
    private Map<String, SourceIdentityBatch.User> users = new LinkedHashMap<>();

    record Cursor(String since, String highWater, String next, UUID run, boolean hintsDone) {
    }

    // holders resolved as far as possible; per-issue holders are flags
    record Access(Grants grants, boolean reporter, boolean assignee, String lead) {
    }

    @SuppressWarnings("unchecked")
    JiraConnector(ConnectorDefinition def, Credentials credentials, SourceHttp http, String gateway,
            AtlassianSites sites, JsonMapper json) {
        this.sites = sites;
        this.def = def;
        this.credentials = credentials;
        this.http = http;
        this.gateway = gateway;
        this.json = json;
        this.site = def.requireString("siteUrl").replaceAll("/+$", "");
        this.projects = (List<String>) def.config().getOrDefault("projects", List.of());
        this.appRoleIsTenant = "tenant".equals(def.config().get("applicationRoleAccess"));
        this.includeComments = !Boolean.FALSE.equals(def.config().get("includeComments"));
        this.pageSize = def.intOr("pageSize", 50);
    }

    private AtlassianClient client() throws ConnectorException {
        if (client == null) {
            client = AtlassianClient.create(def, credentials, http, gateway, "jira", sites);
        }
        return client;
    }

    /**
     * Creates the approved issue as the connector's account (whatever it may do in Jira). The issue carries
     * the action's marker label; an issue already carrying it is returned instead, so a retry never creates a
     * second one. Without a project key in the payload, the connector's only configured project is used.
     */
    @Override
    public CreatedIssue createIssue(NewIssue issue) throws ConnectorException {
        String marker = issue.marker() == null ? "" : issue.marker().replaceAll("[^A-Za-z0-9_-]", "");
        if (marker.isEmpty()) {
            throw ConnectorException.permanent("an approved action needs its marker label");
        }
        String project = issue.projectKey() != null && !issue.projectKey().isBlank() ? issue.projectKey()
                : projects.size() == 1 ? projects.getFirst() : null;
        if (project == null) {
            throw ConnectorException.permanent("no Jira project chosen: edit the proposal's project key before approving");
        }
        JsonNode found = client().get("/rest/api/3/search/jql?maxResults=1&fields=summary&jql="
                + SourceHttp.enc("labels = \"" + marker + "\""));
        for (JsonNode existing : found.path("issues")) {
            String key = existing.path("key").asString();
            return new CreatedIssue(key, site + "/browse/" + key, true);
        }
        var fields = new LinkedHashMap<String, Object>();
        fields.put("project", Map.of("key", project));
        fields.put("issuetype", Map.of("name", issue.issueType() == null ? "Task" : issue.issueType()));
        fields.put("summary", issue.summary());
        fields.put("description", adf(issue.description() == null ? "" : issue.description()));
        fields.put("labels", List.of(marker, "teambrain"));
        if (issue.priority() != null) {
            fields.put("priority", Map.of("name", issue.priority()));
        }
        JsonNode created;
        try {
            created = client().post("/rest/api/3/issue", Map.of("fields", fields));
        } catch (ConnectorException e) {
            if (issue.priority() == null || e.kind() != ConnectorException.Kind.PERMANENT) {
                throw e;
            }
            // some projects don't show the priority field: create without it rather than fail
            fields.remove("priority");
            created = client().post("/rest/api/3/issue", Map.of("fields", fields));
        }
        String key = created.path("key").asString();
        if (key.isEmpty()) {
            throw ConnectorException.permanent("Jira didn't return the new issue's key");
        }
        return new CreatedIssue(key, site + "/browse/" + key, false);
    }

    // Atlassian Document Format: one paragraph per line, plain text
    private static Map<String, Object> adf(String text) {
        var content = new ArrayList<Object>();
        for (String line : text.split("\\n")) {
            content.add(line.isBlank() ? Map.of("type", "paragraph", "content", List.of())
                    : Map.of("type", "paragraph", "content", List.of(Map.of("type", "text", "text", line))));
        }
        return Map.of("type", "doc", "version", 1, "content", content);
    }

    @Override
    public ConnectionTest testConnection() throws ConnectorException {
        JsonNode me = client().get("/rest/api/3/myself");
        return ConnectionTest.ok("connected as " + me.path("displayName").asString(""),
                Map.of("accountId", me.path("accountId").asString("")));
    }

    @Override
    public SyncPage fetch(SyncCursor syncCursor, SyncContext ctx) throws ConnectorException {
        Cursor c = syncCursor.isStart() ? null : json.readValue(syncCursor.value(), Cursor.class);
        String since = c == null ? null : c.since();
        if (c == null || !ctx.runId().equals(c.run())) {
            c = new Cursor(since, since, null, ctx.runId(), false);
        }
        if (!c.hintsDone() && !ctx.hints().isEmpty()) {
            return hints(ctx, new Cursor(c.since(), c.highWater(), null, c.run(), true));
        }
        String jql = (projects.isEmpty() ? "" : "project in (" + String.join(",", projects) + ") AND ");
        if (ctx.reconcile()) {
            jql = (jql.isEmpty() ? "" : jql.substring(0, jql.length() - 5)) + " ORDER BY key ASC";
        } else {
            // JQL dates are minutes in the user's time zone: look a day back and skip what we've seen
            Instant from = c.since() == null ? Instant.EPOCH : Instant.parse(c.since()).minus(1, ChronoUnit.DAYS);
            jql += "updated >= \"" + JQL_TIME.format(from) + "\" ORDER BY updated ASC";
        }
        JsonNode result = client().get("/rest/api/3/search/jql?maxResults=" + pageSize + "&fields=" + FIELDS
                + "&jql=" + SourceHttp.enc(jql.strip()) + (c.next() == null ? "" : "&nextPageToken=" + SourceHttp.enc(c.next())));
        var docs = new ArrayList<SourceDocument>();
        String highWater = c.highWater();
        var skipped = new ArrayList<String>();
        for (JsonNode issue : result.path("issues")) {
            Instant updated;
            try {
                updated = time(issue.path("fields").path("updated").asString(null));
                if (!ctx.reconcile() && c.since() != null && updated != null
                        && updated.isBefore(Instant.parse(c.since()))) {
                    continue;
                }
                docs.add(issue(issue, ctx));
            } catch (RuntimeException e) {
                // one issue with malformed data is skipped, not the page
                Malformed.skip(log, JiraConnectorFactory.TYPE, issue.path("id").asString(null), e, skipped);
                continue;
            }
            if (updated != null && (highWater == null || updated.isAfter(Instant.parse(highWater)))) {
                highWater = updated.toString();
            }
        }
        String next = result.path("nextPageToken").asString(null);
        boolean more = next != null && !result.path("isLast").asBoolean(false);
        Cursor cursor = more ? new Cursor(c.since(), highWater, next, c.run(), true)
                : new Cursor(ctx.reconcile() ? c.since() : highWater, highWater, null, c.run(), true);
        var page = new SyncPage(docs, List.of(), new SyncCursor(json.writeValueAsString(cursor)), more)
                .withIdentities(drainIdentities()).withSkipped(skipped);
        return ctx.reconcile() ? page.withSweeps(List.of(SyncPage.SweepScope.everything())) : page;
    }

    private SyncPage hints(SyncContext ctx, Cursor next) throws ConnectorException {
        var docs = new ArrayList<SourceDocument>();
        var deletions = new ArrayList<DeletedDocument>();
        var skipped = new ArrayList<String>();
        for (String id : ctx.hints()) {
            try {
                JsonNode issue = client().get("/rest/api/3/issue/" + SourceHttp.enc(id) + "?fields=" + FIELDS);
                docs.add(issue(issue, ctx));
            } catch (SourceHttp.NotFound | SourceHttp.Forbidden e) {
                // deleted, or the connector can no longer see it: either way it must stop being readable
                deletions.add(DeletedDocument.unknownVersion(id));
            } catch (RuntimeException e) {
                Malformed.skip(log, JiraConnectorFactory.TYPE, id, e, skipped);
            }
        }
        return new SyncPage(docs, deletions, new SyncCursor(json.writeValueAsString(next)), true)
                .withIdentities(drainIdentities()).withSkipped(skipped);
    }

    @Override
    public boolean checksPermissions() {
        return true;
    }

    @Override
    public SourcePermissions currentPermissions(String externalId, SyncContext ctx) throws ConnectorException {
        try {
            JsonNode issue = client().get("/rest/api/3/issue/" + SourceHttp.enc(externalId) + "?fields=" + FIELDS);
            return SourcePermissions.of(issue(issue, ctx));
        } catch (SourceHttp.NotFound | SourceHttp.Forbidden e) {
            // same as a webhook hint: gone, or the connector can't see it any more
            return SourcePermissions.gone();
        }
    }

    private SourceDocument issue(JsonNode issue, SyncContext ctx) throws ConnectorException {
        JsonNode f = issue.path("fields");
        String key = issue.path("key").asString();
        String project = f.path("project").path("key").asString();
        String reporter = account(f.path("reporter"));
        String assignee = account(f.path("assignee"));

        var sets = new ArrayList<Grants>();
        sets.add(resolve(project(project), reporter, assignee));
        String level = f.path("security").path("id").asString(null);
        if (level != null) {
            sets.add(resolve(level(level, project), reporter, assignee));
        }
        var resolved = Grants.intersect(sets, ctx.tenantSlug(), def.sourceKey(), this::groupMembers);

        var text = new StringBuilder(key).append(": ").append(f.path("summary").asString("")).append("\n\n")
                .append("Status: ").append(f.path("status").path("name").asString("")).append('\n')
                .append("Type: ").append(f.path("issuetype").path("name").asString("")).append("\n\n")
                .append(Adf.toText(f.path("description")));
        int hiddenComments = 0;
        if (includeComments) {
            var comments = f.path("comment").path("comments");
            if (!comments.isEmpty()) {
                text.append("\n\nComments:\n");
            }
            for (JsonNode cm : comments) {
                if (cm.has("visibility")) {
                    // restricted to a role/group: leaving it out is simpler than per-comment ACLs
                    hiddenComments++;
                    continue;
                }
                text.append("- ").append(cm.path("author").path("displayName").asString("someone")).append(": ")
                        .append(Adf.toText(cm.path("body")).replace('\n', ' ')).append('\n');
            }
        }
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("key", key);
        metadata.put("project", project);
        metadata.put("status", f.path("status").path("name").asString(""));
        metadata.put("issueType", f.path("issuetype").path("name").asString(""));
        metadata.put("priority", f.path("priority").path("name").asString(""));
        metadata.put("statusCategory", f.path("status").path("statusCategory").path("key").asString(""));
        metadata.put("labels", labels(f.path("labels")));
        metadata.put("reporter", reporter == null ? "" : reporter);
        metadata.put("assignee", assignee == null ? "" : assignee);
        metadata.put("created", f.path("created").asString(""));
        metadata.put("resolved", f.path("resolutiondate").asString(""));
        if (level != null) {
            metadata.put("securityLevel", f.path("security").path("name").asString(level));
        }
        if (hiddenComments > 0) {
            metadata.put("restrictedCommentsOmitted", hiddenComments);
        }
        if (resolved.note() != null) {
            metadata.put("permissionNote", resolved.note());
        }
        Instant updated = time(f.path("updated").asString(null));
        var doc = new SourceDocument(issue.path("id").asString(), updated == null ? 0 : updated.toEpochMilli(),
                key + ": " + f.path("summary").asString(""), site + "/browse/" + key, "issue", updated, metadata,
                resolved.acl(), text.toString().getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8");
        return resolved.complete() ? doc : doc.withIncompletePermissions(resolved.note());
    }

    private static Grants resolve(Access access, String reporter, String assignee) {
        var g = Grants.builder().addAll(access.grants());
        if (access.reporter() && reporter != null) {
            g.user(reporter);
        }
        if (access.assignee() && assignee != null) {
            g.user(assignee);
        }
        if (access.lead() != null) {
            g.user(access.lead());
        }
        return g.build();
    }

    private Access project(String key) throws ConnectorException {
        if (projectAccess.containsKey(key)) {
            return projectAccess.get(key);
        }
        Access access;
        try {
            JsonNode project = client().get("/rest/api/3/project/" + SourceHttp.enc(key));
            String lead = account(project.path("lead"));
            String schemeId = client().get("/rest/api/3/project/" + SourceHttp.enc(key) + "/permissionscheme")
                    .path("id").asString();
            JsonNode scheme = client().get("/rest/api/3/permissionscheme/" + schemeId + "?expand=permissions");
            var grants = new ArrayList<JsonNode>();
            for (JsonNode p : scheme.path("permissions")) {
                String perm = p.path("permission").asString("");
                if ("BROWSE_PROJECTS".equals(perm) || "BROWSE".equals(perm)) {
                    grants.add(p.path("holder"));
                }
            }
            access = holders(grants, key, lead);
        } catch (SourceHttp.Forbidden e) {
            access = new Access(Grants.builder().incomplete("not allowed to read the permission scheme of " + key)
                    .build(), false, false, null);
        }
        projectAccess.put(key, access);
        return access;
    }

    private Access level(String levelId, String project) throws ConnectorException {
        if (levelAccess.containsKey(levelId)) {
            return levelAccess.get(levelId);
        }
        Access access;
        try {
            var holders = new ArrayList<JsonNode>();
            int start = 0;
            while (true) {
                JsonNode page = client().get("/rest/api/3/issuesecurityschemes/level/member?levelId=" + levelId
                        + "&startAt=" + start + "&maxResults=50");
                page.path("values").forEach(v -> holders.add(v.path("holder")));
                if (page.path("isLast").asBoolean(true) || page.path("values").isEmpty()) {
                    break;
                }
                start += page.path("values").size();
            }
            access = holders(holders, project, null);
        } catch (SourceHttp.Forbidden e) {
            access = new Access(Grants.builder().incomplete("not allowed to read members of security level " + levelId)
                    .build(), false, false, null);
        }
        levelAccess.put(levelId, access);
        return access;
    }

    private Access holders(List<JsonNode> holders, String project, String lead) throws ConnectorException {
        var g = Grants.builder();
        boolean reporter = false;
        boolean assignee = false;
        String projectLead = null;
        for (JsonNode h : holders) {
            String type = h.path("type").asString("");
            String value = h.path("value").asString(h.path("parameter").asString(""));
            switch (type) {
                case "user" -> g.user(value);
                case "group" -> {
                    g.group(value);
                    groupsSeen.add(value);
                }
                case "projectRole" -> roleActors(project, h.path("parameter").asString(value), g);
                case "reporter" -> reporter = true;
                case "assignee" -> assignee = true;
                case "projectLead" -> projectLead = lead;
                case "anyone" -> g.everyone();
                case "applicationRole" -> {
                    if (appRoleIsTenant) {
                        g.everyone();
                    } else {
                        g.opaque("application-role:" + (value.isEmpty() ? "any" : value));
                    }
                }
                default -> g.incomplete("unsupported permission holder type '" + type + "'");
            }
        }
        return new Access(g.build(), reporter, assignee, projectLead);
    }

    private void roleActors(String project, String roleId, Grants.Builder g) throws ConnectorException {
        JsonNode role = client().get("/rest/api/3/project/" + SourceHttp.enc(project) + "/role/" + roleId);
        for (JsonNode actor : role.path("actors")) {
            if (actor.has("actorUser")) {
                g.user(actor.path("actorUser").path("accountId").asString());
            } else if (actor.has("actorGroup")) {
                String gid = actor.path("actorGroup").path("groupId").asString();
                g.group(gid);
                groupsSeen.add(gid);
            }
        }
    }

    /*
     * Current members of a group, read from Jira the first time a run needs them. Intersections
     * need them before the issue is stored, so the stored memberships (from an earlier page or
     * run) would be stale or missing.
     */
    private Optional<Set<String>> groupMembers(String gid) {
        return members.computeIfAbsent(gid, id -> {
            try {
                var ids = new HashSet<String>();
                int start = 0;
                while (true) {
                    JsonNode page = client().get("/rest/api/3/group/member?groupId=" + SourceHttp.enc(id)
                            + "&includeInactiveUsers=false&startAt=" + start + "&maxResults=50");
                    for (JsonNode u : page.path("values")) {
                        ids.add(u.path("accountId").asString());
                        account(u);
                    }
                    if (page.path("isLast").asBoolean(true) || page.path("values").isEmpty()) {
                        break;
                    }
                    start += page.path("values").size();
                }
                return Optional.of(ids);
            } catch (ConnectorException e) {
                // not allowed (or failed): the group grants nobody here (fail closed)
                return Optional.empty();
            }
        });
    }

    // users seen so far, plus the members of every group a grant mentioned
    private SourceIdentityBatch drainIdentities() {
        var memberLists = new ArrayList<SourceIdentityBatch.GroupMembers>();
        var groups = new ArrayList<SourceIdentityBatch.Group>();
        for (String gid : groupsSeen) {
            var known = groupMembers(gid);
            if (known.isPresent()) {
                memberLists.add(new SourceIdentityBatch.GroupMembers(gid,
                        known.get().stream().sorted().map(SourceIdentityBatch.Member::user).toList()));
            } else {
                groups.add(new SourceIdentityBatch.Group(gid, null, Map.of()));
            }
        }
        groupsSeen.clear();
        var batch = new SourceIdentityBatch(List.copyOf(users.values()), groups, memberLists);
        users = new LinkedHashMap<>();
        return batch;
    }

    private String account(JsonNode user) {
        if (user == null || user.isMissingNode() || user.isNull()) {
            return null;
        }
        String id = user.path("accountId").asString(null);
        if (id != null) {
            String email = user.path("emailAddress").asString(null);
            // customer (service desk) and app accounts can carry addresses nobody verified
            boolean verified = email != null && "atlassian".equals(user.path("accountType").asString(""));
            users.put(id, new SourceIdentityBatch.User(id, email, verified, user.path("displayName").asString(null),
                    user.path("active").asBoolean(true), Map.of()));
        }
        return id;
    }

    private static List<String> labels(JsonNode array) {
        var out = new ArrayList<String>();
        array.forEach(n -> out.add(n.asString()));
        return out;
    }

    static Instant time(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return Instant.from(JIRA_TIME.parse(s));
        } catch (RuntimeException e) {
            return Instant.parse(s);
        }
    }
}
