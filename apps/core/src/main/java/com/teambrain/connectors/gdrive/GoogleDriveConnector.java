package com.teambrain.connectors.gdrive;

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
import com.teambrain.identity.SourceIdentityBatch;
import com.teambrain.permissions.Acl;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/*
 * First run: take a changes start token, then list every file. Afterwards: changes.list from the
 * saved token (adds, edits, permission changes, trashing and removals all show up there).
 * Reconcile: list everything again and let the engine sweep what's gone.
 *
 * Permissions come from permissions.list for each file (files.get doesn't return them for
 * shared drives, or when the caller can't share). If that call is refused, the file is
 * quarantined rather than guessed.
 */
class GoogleDriveConnector implements Connector {

    private static final Logger log = LoggerFactory.getLogger(GoogleDriveConnector.class);
    static final String FOLDER = "application/vnd.google-apps.folder";
    private static final String FILE_FIELDS = "id,name,mimeType,version,modifiedTime,createdTime,trashed,parents,"
            + "owners(emailAddress,displayName,permissionId),webViewLink,size,driveId";
    private static final Map<String, String> EXPORTS = Map.of(
            "application/vnd.google-apps.document", "text/plain",
            "application/vnd.google-apps.spreadsheet", "text/csv",
            "application/vnd.google-apps.presentation", "text/plain");
    private static final Set<String> DOWNLOADABLE = Set.of("application/pdf", "application/json", "application/xml",
            "application/rtf", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation");

    private final ConnectorDefinition def;
    private final SourceHttp http;
    private final SourceHttp.Auth auth;
    private final String api;
    private final JsonMapper json;
    private final Clock clock;
    private final String corpus;
    private final String driveId;
    private final long maxBytes;
    private final List<String> tenantDomains;
    private final int pageSize;
    private final boolean syncGroupMembers;
    private final Duration groupRefresh;

    /**
     * {@code phase}: list (first listing), changes (change feed), groups (reading group members from the
     * Admin Directory, then back to the change feed). {@code groupsAt}: when members were last read.
     */
    record Cursor(String phase, String listToken, String changeToken, String startToken, String groupsToken,
            String groupsAt) {

        Cursor(String phase, String listToken, String changeToken, String startToken) {
            this(phase, listToken, changeToken, startToken, null, null);
        }
    }

    @SuppressWarnings("unchecked")
    GoogleDriveConnector(ConnectorDefinition def, Credentials credentials, SourceHttp http, String api, JsonMapper json,
            Clock clock, long maxFileBytesLimit) {
        this.def = def;
        this.http = http;
        this.api = api;
        this.json = json;
        this.clock = clock;
        this.auth = SourceHttp.Auth.bearer(new SourceHttp.TokenSource() {
            @Override
            public String token() throws ConnectorException {
                return credentials.accessToken();
            }

            @Override
            public void invalidate() {
                credentials.invalidateAccessToken();
            }
        });
        this.corpus = (String) def.config().getOrDefault("corpus", "user");
        this.driveId = (String) def.config().get("driveId");
        // never above what indexing would take anyway (the config may predate the check in the factory)
        this.maxBytes = Math.min(((Number) def.config().getOrDefault("maxFileBytes", 10_000_000)).longValue(),
                maxFileBytesLimit);
        this.tenantDomains = ((List<String>) def.config().getOrDefault("tenantDomains", List.of())).stream()
                .map(String::toLowerCase).toList();
        this.pageSize = def.intOr("pageSize", 100);
        this.syncGroupMembers = Boolean.TRUE.equals(def.config().get("syncGroupMembers"));
        this.groupRefresh = Duration.ofMinutes(def.intOr("groupRefreshMinutes", 30));
    }

    @Override
    public ConnectionTest testConnection() throws ConnectorException {
        JsonNode about = http.getJson(api + "/drive/v3/about?fields=user(emailAddress,displayName)", auth);
        return ConnectionTest.ok("connected as " + about.path("user").path("emailAddress").asString(),
                Map.of("user", about.path("user").path("emailAddress").asString()));
    }

    @Override
    public SyncPage fetch(SyncCursor syncCursor, SyncContext ctx) throws ConnectorException {
        Cursor c = syncCursor.isStart() ? null : json.readValue(syncCursor.value(), Cursor.class);
        if (c != null && "groups".equals(c.phase())) {
            return groups(c, ctx);
        }
        if (ctx.reconcile()) {
            return list(c == null ? null : c.listToken(), null, ctx, true);
        }
        if (c == null) {
            // take the token before listing so nothing that changes during the listing is missed
            String start = http.getJson(api + "/drive/v3/changes/startPageToken?supportsAllDrives=true" + driveParam(),
                    auth).path("startPageToken").asString();
            return list(null, start, ctx, false);
        }
        if ("list".equals(c.phase())) {
            return list(c.listToken(), c.startToken(), ctx, false);
        }
        if (syncGroupMembers && groupsDue(c)) {
            return groups(new Cursor("groups", null, c.changeToken(), null, null, c.groupsAt()), ctx);
        }
        try {
            return changes(c.changeToken(), c.groupsAt(), ctx);
        } catch (SourceHttp.NotFound e) {
            log.warn("Drive change token for {} is no longer valid; starting over with a full listing", def.name());
            String start = http.getJson(api + "/drive/v3/changes/startPageToken?supportsAllDrives=true" + driveParam(),
                    auth).path("startPageToken").asString();
            return list(null, start, ctx, false);
        }
    }

    private SyncPage list(String pageToken, String startToken, SyncContext ctx, boolean reconcile)
            throws ConnectorException {
        String url = api + "/drive/v3/files?q=" + SourceHttp.enc("trashed = false") + "&pageSize=" + pageSize
                + "&fields=" + SourceHttp.enc("nextPageToken,files(" + FILE_FIELDS + ")")
                + "&supportsAllDrives=true" + scope()
                + (pageToken == null ? "" : "&pageToken=" + SourceHttp.enc(pageToken));
        JsonNode page = http.getJson(url, auth);
        var docs = new ArrayList<SourceDocument>();
        var identities = new Identities();
        var skipped = new ArrayList<String>();
        for (JsonNode file : page.path("files")) {
            add(file, ctx, identities, docs, skipped);
        }
        String next = page.path("nextPageToken").asString(null);
        Cursor cursor = next != null
                ? new Cursor("list", next, null, startToken)
                // after the last file, the groups' members (a reconcile must see them too, or its identity
                // sweep would drop the accounts only group membership mentions)
                : syncGroupMembers ? new Cursor("groups", null, startToken, null, null, null)
                : new Cursor("changes", null, startToken, null);
        var result = new SyncPage(docs, List.of(), new SyncCursor(json.writeValueAsString(cursor)),
                next != null || syncGroupMembers)
                .withIdentities(identities.batch()).withSkipped(skipped);
        return reconcile ? result.withSweeps(List.of(SyncPage.SweepScope.everything())) : result;
    }

    private SyncPage changes(String token, String groupsAt, SyncContext ctx) throws ConnectorException {
        String url = api + "/drive/v3/changes?pageToken=" + SourceHttp.enc(token) + "&pageSize=" + pageSize
                + "&includeRemoved=true&supportsAllDrives=true" + changeScope()
                + "&fields=" + SourceHttp.enc("nextPageToken,newStartPageToken,changes(changeType,removed,fileId,time,file("
                        + FILE_FIELDS + "))");
        JsonNode page = http.getJson(url, auth);
        var docs = new ArrayList<SourceDocument>();
        var deletions = new ArrayList<DeletedDocument>();
        var identities = new Identities();
        var skipped = new ArrayList<String>();
        for (JsonNode change : page.path("changes")) {
            if (!"file".equals(change.path("changeType").asString("file"))) {
                continue;
            }
            JsonNode file = change.path("file");
            if (change.path("removed").asBoolean(false) || file.isMissingNode()) {
                // removed from what we can see (deleted, or access revoked): no version available
                deletions.add(DeletedDocument.unknownVersion(change.path("fileId").asString()));
            } else if (file.path("trashed").asBoolean(false)) {
                deletions.add(new DeletedDocument(file.path("id").asString(), file.path("version").asLong()));
            } else {
                add(file, ctx, identities, docs, skipped);
            }
        }
        String next = page.path("nextPageToken").asString(null);
        String fresh = page.path("newStartPageToken").asString(null);
        var cursor = new Cursor("changes", null, next != null ? next : fresh, null, null, groupsAt);
        return new SyncPage(docs, deletions, new SyncCursor(json.writeValueAsString(cursor)), next != null)
                .withIdentities(identities.batch()).withSkipped(skipped);
    }

    // a file with malformed metadata (say, a modifiedTime that doesn't parse) is skipped, not the page
    private void add(JsonNode file, SyncContext ctx, Identities identities, List<SourceDocument> docs,
            List<String> skipped) throws ConnectorException {
        try {
            docs.add(document(file, ctx, identities));
        } catch (RuntimeException e) {
            Malformed.skip(log, GoogleDriveConnectorFactory.TYPE, file.path("id").asString(null), e, skipped);
        }
    }

    private SourceDocument document(JsonNode file, SyncContext ctx, Identities identities) throws ConnectorException {
        String id = file.path("id").asString();
        String mime = file.path("mimeType").asString();
        var metadata = new HashMap<String, Object>();
        metadata.put("mimeType", mime);
        metadata.put("parents", stringList(file.path("parents")));
        if (file.hasNonNull("driveId")) {
            metadata.put("driveId", file.path("driveId").asString());
        }
        if (file.path("owners").size() > 0) {
            metadata.put("owner", file.path("owners").get(0).path("emailAddress").asString(""));
        }
        metadata.put("createdTime", file.path("createdTime").asString(""));

        Content content = content(id, mime, file.path("size").asLong(-1));
        metadata.put("contentStatus", content.status());

        var doc = new SourceDocument(id, file.path("version").asLong(), file.path("name").asString(),
                file.path("webViewLink").asString(null), FOLDER.equals(mime) ? "folder" : "file",
                instant(file.path("modifiedTime").asString(null)), metadata, Acl.nobody(),
                content.bytes(), content.type());
        Grants grants = permissions(id, identities);
        var resolved = grants.toAcl(ctx.tenantSlug(), def.sourceKey());
        if (!resolved.complete()) {
            return doc.withIncompletePermissions(resolved.note());
        }
        return new SourceDocument(doc.externalId(), doc.version(), doc.title(), doc.url(), doc.docType(),
                doc.updatedAt(), doc.metadata(), resolved.acl(), doc.content(), doc.contentType());
    }

    @Override
    public boolean checksPermissions() {
        return true;
    }

    // two calls: is the file still there (and in scope), then its sharing
    @Override
    public SourcePermissions currentPermissions(String externalId, SyncContext ctx) throws ConnectorException {
        JsonNode file;
        try {
            file = http.getJson(api + "/drive/v3/files/" + SourceHttp.enc(externalId)
                    + "?supportsAllDrives=true&fields=id,trashed,driveId", auth);
        } catch (SourceHttp.NotFound e) {
            return SourcePermissions.gone();
        } catch (SourceHttp.Forbidden e) {
            return new SourcePermissions(true, Acl.nobody(), false, "Drive refused to show this file");
        }
        String fileDrive = file.path("driveId").asString(null);
        boolean inScope = "drive".equals(corpus) ? driveId.equals(fileDrive) : fileDrive == null;
        if (file.path("trashed").asBoolean(false) || !inScope) {
            return SourcePermissions.gone();
        }
        var resolved = permissions(externalId, new Identities()).toAcl(ctx.tenantSlug(), def.sourceKey());
        return new SourcePermissions(true, resolved.acl(), resolved.complete(), resolved.note());
    }

    record Content(byte[] bytes, String type, String status) {
    }

    private Content content(String id, String mime, long size) throws ConnectorException {
        try {
            if (EXPORTS.containsKey(mime)) {
                String target = EXPORTS.get(mime);
                byte[] b = http.getBytes(api + "/drive/v3/files/" + id + "/export?mimeType=" + SourceHttp.enc(target),
                        auth, maxBytes);
                return new Content(b, target + "; charset=utf-8", "exported");
            }
            boolean downloadable = mime.startsWith("text/") || DOWNLOADABLE.contains(mime);
            if (!downloadable) {
                return new Content(new byte[0], mime, FOLDER.equals(mime) ? "folder" : "unsupported_type");
            }
            if (size > maxBytes) {
                return new Content(new byte[0], mime, "too_large");
            }
            byte[] b = http.getBytes(api + "/drive/v3/files/" + id + "?alt=media&supportsAllDrives=true", auth, maxBytes);
            return new Content(b, mime, "downloaded");
        } catch (SourceHttp.TooLarge e) {
            return new Content(new byte[0], mime, "too_large");
        } catch (SourceHttp.Forbidden e) {
            // e.g. owner disabled download for viewers; keep the metadata, say why there's no content
            return new Content(new byte[0], mime, "download_forbidden");
        }
    }

    /*
     * user   -> i:gdrive:<permission id> (Google uses the account id as the permission id)
     * group  -> s:gdrive:<permission id> (members aren't listed: grants nobody until they are)
     * domain -> everyone, only if discoverable and the domain belongs to this tenant;
     *           link-only domain sharing stays a named group nobody resolves to
     * anyone -> everyone if discoverable (public on the web); link-only stays unresolved
     */
    private Grants permissions(String fileId, Identities identities) throws ConnectorException {
        var grants = Grants.builder();
        String token = null;
        do {
            JsonNode page;
            try {
                page = http.getJson(api + "/drive/v3/files/" + fileId + "/permissions?supportsAllDrives=true&pageSize=100"
                        + "&fields=" + SourceHttp.enc("nextPageToken,permissions(id,type,role,emailAddress,domain,"
                                + "allowFileDiscovery,deleted,expirationTime,displayName)")
                        + (token == null ? "" : "&pageToken=" + SourceHttp.enc(token)), auth);
            } catch (SourceHttp.Forbidden | SourceHttp.NotFound e) {
                return grants.incomplete("Drive refused to list this file's permissions").build();
            }
            for (JsonNode p : page.path("permissions")) {
                if (p.path("deleted").asBoolean(false) || expired(p.path("expirationTime").asString(null))) {
                    continue;
                }
                String pid = p.path("id").asString();
                boolean discoverable = p.path("allowFileDiscovery").asBoolean(false);
                switch (p.path("type").asString("")) {
                    case "user" -> {
                        grants.user(pid);
                        identities.user(pid, p.path("emailAddress").asString(null), p.path("displayName").asString(null));
                    }
                    case "group" -> {
                        grants.group(pid);
                        identities.group(pid, p.path("emailAddress").asString(null));
                    }
                    case "domain" -> {
                        String domain = p.path("domain").asString("").toLowerCase();
                        if (discoverable && tenantDomains.contains(domain)) {
                            grants.everyone();
                        } else {
                            grants.opaque("domain:" + domain);
                        }
                    }
                    case "anyone" -> {
                        if (discoverable) {
                            grants.everyone();
                        } else {
                            grants.opaque("anyone-with-link");
                        }
                    }
                    default -> grants.incomplete("unknown Drive permission type " + p.path("type").asString());
                }
            }
            token = page.path("nextPageToken").asString(null);
        } while (token != null);
        return grants.build();
    }

    private boolean groupsDue(Cursor c) {
        return c.groupsAt() == null || Instant.parse(c.groupsAt()).plus(groupRefresh).isBefore(clock.instant());
    }

    /*
     * Members of the workspace's Google Groups (Admin Directory, read-only scope; needs a Workspace admin's
     * consent). Group and account ids are the ones Drive uses as permission ids, so a file shared with a
     * group (s:gdrive:<group id>) reaches its members, nested groups included. Each page replaces the
     * stored member lists of the groups on it. Without the scope (403) nothing changes: group shares keep
     * granting nobody, and the sync carries on.
     */
    private SyncPage groups(Cursor c, SyncContext ctx) throws ConnectorException {
        String url = api + "/admin/directory/v1/groups?customer=my_customer&maxResults=50"
                + (c.groupsToken() == null ? "" : "&pageToken=" + SourceHttp.enc(c.groupsToken()));
        var identities = new Identities();
        JsonNode page;
        try {
            page = http.getJson(url, auth);
        } catch (SourceHttp.Forbidden | SourceHttp.NotFound e) {
            log.warn("Drive connector {}: can't read Google Groups (Admin Directory refused); group shares grant "
                    + "nobody until it can", def.name());
            return doneWithGroups(c, identities, ctx);
        }
        for (JsonNode g : page.path("groups")) {
            String groupId = g.path("id").asString(null);
            if (groupId == null) {
                continue;
            }
            identities.group(groupId, g.path("email").asString(null));
            var members = new ArrayList<SourceIdentityBatch.Member>();
            String token = null;
            boolean complete = true;
            do {
                JsonNode mp;
                try {
                    mp = http.getJson(api + "/admin/directory/v1/groups/" + SourceHttp.enc(groupId)
                            + "/members?maxResults=200" + (token == null ? "" : "&pageToken=" + SourceHttp.enc(token)), auth);
                } catch (SourceHttp.Forbidden | SourceHttp.NotFound e) {
                    complete = false;
                    break;
                }
                for (JsonNode m : mp.path("members")) {
                    String id = m.path("id").asString(null);
                    if (id == null) {
                        continue;
                    }
                    switch (m.path("type").asString("")) {
                        case "USER" -> {
                            members.add(SourceIdentityBatch.Member.user(id));
                            identities.member(id, m.path("email").asString(null),
                                    !"SUSPENDED".equals(m.path("status").asString("ACTIVE")));
                        }
                        case "GROUP" -> members.add(SourceIdentityBatch.Member.group(id));
                        // CUSTOMER (everyone in the organisation) and unknown kinds: not expanded, narrower is safe
                        default -> {
                        }
                    }
                }
                token = mp.path("nextPageToken").asString(null);
            } while (token != null);
            // a group whose members couldn't all be read keeps its last known list rather than a partial one
            if (complete) {
                identities.members(groupId, members);
            }
        }
        String next = page.path("nextPageToken").asString(null);
        if (next != null) {
            var cursor = new Cursor("groups", null, c.changeToken(), null, next, c.groupsAt());
            return new SyncPage(List.of(), List.of(), new SyncCursor(json.writeValueAsString(cursor)), true)
                    .withIdentities(identities.batch());
        }
        return doneWithGroups(c, identities, ctx);
    }

    private SyncPage doneWithGroups(Cursor c, Identities identities, SyncContext ctx) {
        var cursor = new Cursor("changes", null, c.changeToken(), null, null, clock.instant().toString());
        // an incremental run goes on with the change feed; a reconcile pass is complete
        var page = new SyncPage(List.of(), List.of(), new SyncCursor(json.writeValueAsString(cursor)), !ctx.reconcile())
                .withIdentities(identities.batch());
        return ctx.reconcile() ? page.withSweeps(List.of(SyncPage.SweepScope.everything())) : page;
    }

    private boolean expired(String expiration) {
        return expiration != null && Instant.parse(expiration).isBefore(clock.instant());
    }

    // listing and the change feed must cover exactly the same files, or reconcile would sweep
    // what the change feed added
    private String scope() {
        return "drive".equals(corpus)
                ? "&corpora=drive&includeItemsFromAllDrives=true&driveId=" + SourceHttp.enc(driveId)
                : "&corpora=user&includeItemsFromAllDrives=false";
    }

    private String changeScope() {
        return "drive".equals(corpus)
                ? "&includeItemsFromAllDrives=true&driveId=" + SourceHttp.enc(driveId)
                : "&includeItemsFromAllDrives=false";
    }

    private String driveParam() {
        return "drive".equals(corpus) ? "&driveId=" + SourceHttp.enc(driveId) : "";
    }

    private static Instant instant(String s) {
        return s == null ? null : Instant.parse(s);
    }

    private static List<String> stringList(JsonNode array) {
        var out = new ArrayList<String>();
        array.forEach(n -> out.add(n.asString()));
        return out;
    }

    // Drive has no user directory without admin scopes: identities come from the permissions we see
    private static final class Identities {
        final Map<String, SourceIdentityBatch.User> users = new LinkedHashMap<>();
        final Map<String, SourceIdentityBatch.Group> groups = new LinkedHashMap<>();

        void user(String id, String email, String name) {
            // Google account emails are verified by Google
            users.putIfAbsent(id, new SourceIdentityBatch.User(id, email, email != null, name, true, Map.of()));
        }

        final List<SourceIdentityBatch.GroupMembers> members = new ArrayList<>();

        void group(String id, String email) {
            groups.putIfAbsent(id, new SourceIdentityBatch.Group(id, email,
                    email == null ? Map.of() : Map.of("email", email)));
        }

        // a group member from the Admin Directory (emails there are the accounts' primary, verified addresses)
        void member(String id, String email, boolean active) {
            users.put(id, new SourceIdentityBatch.User(id, email, email != null, email, active, Map.of()));
        }

        void members(String groupId, List<SourceIdentityBatch.Member> list) {
            members.add(new SourceIdentityBatch.GroupMembers(groupId, list));
        }

        SourceIdentityBatch batch() {
            return new SourceIdentityBatch(List.copyOf(users.values()), List.copyOf(groups.values()), List.copyOf(members));
        }
    }
}
