package com.teambrain.connectors.slack;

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
import com.teambrain.connectors.spi.SyncPage.SweepScope;
import com.teambrain.connectors.spi.SyncPage;
import com.teambrain.connectors.support.Malformed;
import com.teambrain.identity.SourceIdentityBatch;
import com.teambrain.permissions.Acl;
import com.teambrain.permissions.Principal;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/*
 * One document per top-level message, with its thread replies included.
 *
 * Each run: webhook hints (re-read those threads), then users + channels + members, then channel
 * history newer than what we've seen (minus a recent window, so edits and new replies on recent
 * threads are picked up). Reconcile re-reads the last reconcileDays and sweeps what's missing.
 *
 * Only channels the bot is a member of are read. Private channels only with
 * includePrivateChannels=true. Public = workspace members (no guests) or channel members;
 * private = channel members only. Membership is stored as groups, so leaving a channel removes
 * access without rewriting documents.
 */
class SlackConnector implements Connector {

    static final String WORKSPACE = "workspace";
    private static final Logger log = LoggerFactory.getLogger(SlackConnector.class);
    private static final Set<String> SKIPPED_SUBTYPES = Set.of("channel_join", "channel_leave", "channel_topic",
            "channel_purpose", "channel_name", "channel_archive", "channel_unarchive", "group_join", "group_leave");

    private final ConnectorDefinition def;
    private final Credentials credentials;
    private final SourceHttp http;
    private final String api;
    private final JsonMapper json;
    private final Clock clock;
    private final boolean includePrivate;
    // public channels are readable by the whole workspace anyway; joining them saves inviting the app
    // to each one. Private channels still need an invitation.
    private final boolean joinPublic;
    private final List<String> allowlist;
    private final int historyDays;
    private final int recentHours;
    private final int reconcileDays;
    private final int pageSize;
    private final Map<String, String> names = new HashMap<>();

    record Channel(String name, boolean isPrivate, String latest) {
    }

    record Cursor(UUID run, String phase, String domain, List<String> queue, int index, String next,
            Map<String, Channel> known) {
    }

    @SuppressWarnings("unchecked")
    SlackConnector(ConnectorDefinition def, Credentials credentials, SourceHttp http, String api, JsonMapper json,
            Clock clock) {
        this.def = def;
        this.credentials = credentials;
        this.http = http;
        this.api = api.replaceAll("/+$", "");
        this.json = json;
        this.clock = clock;
        this.includePrivate = Boolean.TRUE.equals(def.config().get("includePrivateChannels"));
        this.joinPublic = !Boolean.FALSE.equals(def.config().get("joinPublicChannels"));
        this.allowlist = (List<String>) def.config().getOrDefault("channels", List.of());
        this.historyDays = def.intOr("historyDays", 90);
        this.recentHours = def.intOr("recentHours", 24);
        this.reconcileDays = def.intOr("reconcileDays", 30);
        this.pageSize = def.intOr("pageSize", 200);
    }

    @Override
    public ConnectionTest testConnection() throws ConnectorException {
        JsonNode auth = call("auth.test", "");
        return ConnectionTest.ok("connected to " + auth.path("team").asString("") + " as " + auth.path("user").asString(""),
                Map.of("teamId", auth.path("team_id").asString(""), "url", auth.path("url").asString("")));
    }

    @Override
    public SyncPage fetch(SyncCursor syncCursor, SyncContext ctx) throws ConnectorException {
        Cursor c = syncCursor.isStart() ? null : json.readValue(syncCursor.value(), Cursor.class);
        Map<String, Channel> known = c == null || c.known() == null ? Map.of() : c.known();
        if (c == null || !ctx.runId().equals(c.run())) {
            String phase = ctx.hints().isEmpty() ? "setup" : "hints";
            c = new Cursor(ctx.runId(), phase, c == null ? null : c.domain(), List.of(), 0, null, known);
        }
        return switch (c.phase()) {
            case "hints" -> hints(c, ctx);
            case "setup" -> setup(c, ctx);
            default -> history(c, ctx);
        };
    }

    private SyncPage hints(Cursor c, SyncContext ctx) throws ConnectorException {
        var docs = new ArrayList<SourceDocument>();
        var deletions = new ArrayList<DeletedDocument>();
        String domain = c.domain() != null ? c.domain() : domain();
        for (String hint : ctx.hints()) {
            int slash = hint.indexOf('/');
            if (slash < 0) {
                continue; // channel/user level hints are covered by the setup phase
            }
            String channel = hint.substring(0, slash);
            Channel ch = c.known().get(channel);
            if (ch == null) {
                continue;
            }
            try {
                JsonNode root = firstMessage(channel, hint.substring(slash + 1));
                if (root == null) {
                    deletions.add(DeletedDocument.unknownVersion(hint));
                } else {
                    docs.add(thread(channel, ch, root, domain, ctx));
                }
            } catch (SourceHttp.NotFound e) {
                deletions.add(DeletedDocument.unknownVersion(hint));
            }
        }
        var next = new Cursor(c.run(), "setup", domain, List.of(), 0, null, c.known());
        return new SyncPage(docs, deletions, cursor(next), true);
    }

    private SyncPage setup(Cursor c, SyncContext ctx) throws ConnectorException {
        String domain = domain();
        var users = new ArrayList<SourceIdentityBatch.User>();
        var workspace = new ArrayList<SourceIdentityBatch.Member>();
        String next = null;
        do {
            JsonNode page = call("users.list", "limit=200" + (next == null ? "" : "&cursor=" + SourceHttp.enc(next)));
            for (JsonNode u : page.path("members")) {
                String id = u.path("id").asString();
                boolean deleted = u.path("deleted").asBoolean(false);
                boolean bot = u.path("is_bot").asBoolean(false) || "USLACKBOT".equals(id);
                boolean guest = u.path("is_restricted").asBoolean(false) || u.path("is_ultra_restricted").asBoolean(false);
                String email = u.path("profile").path("email").asString(null);
                String name = u.path("profile").path("real_name").asString(u.path("name").asString(id));
                names.put(id, name);
                // Slack confirms account emails, so they count as verified
                users.add(new SourceIdentityBatch.User(id, email, email != null && !bot, name, !deleted,
                        Map.of("bot", bot, "guest", guest)));
                if (!deleted && !bot && !guest) {
                    workspace.add(SourceIdentityBatch.Member.user(id));
                }
            }
            next = blankToNull(page.path("response_metadata").path("next_cursor").asString(null));
        } while (next != null);

        var groups = new ArrayList<SourceIdentityBatch.Group>();
        var members = new ArrayList<SourceIdentityBatch.GroupMembers>();
        groups.add(new SourceIdentityBatch.Group(WORKSPACE, "Workspace members (no guests)", Map.of()));
        members.add(new SourceIdentityBatch.GroupMembers(WORKSPACE, workspace));

        var accessible = new LinkedHashMap<String, Channel>();
        String types = includePrivate ? "public_channel,private_channel" : "public_channel";
        next = null;
        do {
            JsonNode page = call("conversations.list", "types=" + types + "&exclude_archived=false&limit=200"
                    + (next == null ? "" : "&cursor=" + SourceHttp.enc(next)));
            for (JsonNode ch : page.path("channels")) {
                String id = ch.path("id").asString();
                boolean isPrivate = ch.path("is_private").asBoolean(false);
                if ((isPrivate && !includePrivate) || (!allowlist.isEmpty() && !allowlist.contains(id))) {
                    continue;
                }
                if (!ch.path("is_member").asBoolean(false)) {
                    // a channel read before and no longer joined: someone removed the app; respect that
                    boolean removed = c.known().containsKey(id);
                    boolean archived = ch.path("is_archived").asBoolean(false);
                    if (isPrivate || archived || removed || !joinPublic || !join(id, ch.path("name").asString(id))) {
                        continue;
                    }
                }
                Channel old = c.known().get(id);
                accessible.put(id, new Channel(ch.path("name").asString(id), isPrivate, old == null ? null : old.latest()));
                groups.add(new SourceIdentityBatch.Group(id, "#" + ch.path("name").asString(id),
                        Map.of("private", isPrivate)));
                // a public channel is readable by the whole workspace (no guests): its group contains the
                // workspace group. Documents only name the channel, so a privacy change is a membership
                // change, re-read on every run, and no stored ACL goes stale.
                var channelMembers = new ArrayList<>(channelMembers(id));
                if (!isPrivate) {
                    channelMembers.add(SourceIdentityBatch.Member.group(WORKSPACE));
                }
                members.add(new SourceIdentityBatch.GroupMembers(id, channelMembers));
            }
            next = blankToNull(page.path("response_metadata").path("next_cursor").asString(null));
        } while (next != null);

        if (accessible.isEmpty() && missingJoinScope) {
            // otherwise every run "succeeds" with nothing to read and nobody knows why
            throw ConnectorException.auth("TeamBrain isn't in any Slack channel and can't join public channels: "
                    + "reconnect Slack to allow it (channels:join), or invite the app to the channels to read");
        }
        var sweeps = new ArrayList<SweepScope>();
        for (String id : c.known().keySet()) {
            if (!accessible.containsKey(id)) {
                // the bot left, the channel was deleted, or private channels were switched off
                sweeps.add(new SweepScope(id + "/", null));
            }
        }
        var cursor = new Cursor(c.run(), "history", domain, List.copyOf(accessible.keySet()), 0, null, accessible);
        return new SyncPage(List.of(), List.of(), cursor(cursor), !accessible.isEmpty())
                .withIdentities(new SourceIdentityBatch(users, groups, members))
                .withSweeps(sweeps);
    }

    private List<SourceIdentityBatch.Member> channelMembers(String channel) throws ConnectorException {
        var out = new ArrayList<SourceIdentityBatch.Member>();
        String next = null;
        do {
            JsonNode page = call("conversations.members", "channel=" + channel + "&limit=200"
                    + (next == null ? "" : "&cursor=" + SourceHttp.enc(next)));
            page.path("members").forEach(m -> out.add(SourceIdentityBatch.Member.user(m.asString())));
            next = blankToNull(page.path("response_metadata").path("next_cursor").asString(null));
        } while (next != null);
        return out;
    }

    private SyncPage history(Cursor c, SyncContext ctx) throws ConnectorException {
        if (c.index() >= c.queue().size()) {
            return SyncPage.empty(cursor(c));
        }
        String channel = c.queue().get(c.index());
        Channel ch = c.known().get(channel);
        Instant oldest = oldest(ch, ctx);
        var docs = new ArrayList<SourceDocument>();
        var sweeps = new ArrayList<SweepScope>();
        if (ctx.reconcile() && c.next() == null) {
            sweeps.add(new SweepScope(channel + "/", oldest));
        }
        JsonNode page;
        try {
            page = call("conversations.history", "channel=" + channel + "&limit=" + pageSize + "&oldest="
                    + toTs(oldest) + (c.next() == null ? "" : "&cursor=" + SourceHttp.enc(c.next())));
        } catch (SourceHttp.NotFound e) {
            // lost access between listing and reading; drop it next run
            var known = new LinkedHashMap<>(c.known());
            known.remove(channel);
            return new SyncPage(List.of(), List.of(), cursor(new Cursor(c.run(), "history", c.domain(), c.queue(),
                    c.index() + 1, null, known)), c.index() + 1 < c.queue().size())
                    .withSweeps(List.of(new SweepScope(channel + "/", null)));
        }
        String latest = ch.latest();
        var skipped = new ArrayList<String>();
        for (JsonNode m : page.path("messages")) {
            if (SKIPPED_SUBTYPES.contains(m.path("subtype").asString(""))) {
                continue;
            }
            String ts = m.path("ts").asString();
            if (m.hasNonNull("thread_ts") && !ts.equals(m.path("thread_ts").asString())) {
                continue; // a reply broadcast to the channel; it's part of its thread's document
            }
            try {
                docs.add(thread(channel, ch, m, c.domain(), ctx));
                if (latest == null || new BigDecimal(ts).compareTo(new BigDecimal(latest)) > 0) {
                    latest = ts;
                }
            } catch (RuntimeException e) {
                // one malformed message is skipped, not the channel
                Malformed.skip(log, SlackConnectorFactory.TYPE, channel + "/" + ts, e, skipped);
            }
        }
        String next = page.path("has_more").asBoolean(false)
                ? blankToNull(page.path("response_metadata").path("next_cursor").asString(null)) : null;
        var known = new LinkedHashMap<>(c.known());
        known.put(channel, new Channel(ch.name(), ch.isPrivate(), latest));
        Cursor cursor = next != null
                ? new Cursor(c.run(), "history", c.domain(), c.queue(), c.index(), next, known)
                : new Cursor(c.run(), "history", c.domain(), c.queue(), c.index() + 1, null, known);
        boolean more = next != null || c.index() + 1 < c.queue().size();
        return new SyncPage(docs, List.of(), cursor(cursor), more).withSweeps(sweeps).withSkipped(skipped);
    }

    private Instant oldest(Channel ch, SyncContext ctx) {
        Instant now = clock.instant();
        if (ctx.reconcile()) {
            return now.minus(Duration.ofDays(reconcileDays));
        }
        Instant floor = now.minus(Duration.ofDays(historyDays));
        if (ch.latest() == null) {
            return floor;
        }
        Instant recent = fromTs(ch.latest()).minus(Duration.ofHours(recentHours));
        return recent.isAfter(floor) ? recent : floor;
    }

    @Override
    public boolean checksPermissions() {
        return true;
    }

    // Same rules as the setup phase: the bot must still be in the channel and the channel in scope.
    // Who is in the channel comes from the synced members, not from this check.
    @Override
    public SourcePermissions currentPermissions(String externalId, SyncContext ctx) throws ConnectorException {
        int slash = externalId.indexOf('/');
        if (slash < 0) {
            return SourcePermissions.gone();
        }
        String channel = externalId.substring(0, slash);
        try {
            JsonNode info = call("conversations.info", "channel=" + SourceHttp.enc(channel)).path("channel");
            boolean isPrivate = info.path("is_private").asBoolean(false);
            if (!info.path("is_member").asBoolean(false) || info.path("is_im").asBoolean(false)
                    || info.path("is_mpim").asBoolean(false) || (isPrivate && !includePrivate)
                    || (!allowlist.isEmpty() && !allowlist.contains(channel))
                    || firstMessage(channel, externalId.substring(slash + 1)) == null) {
                return SourcePermissions.gone();
            }
            return new SourcePermissions(true,
                    Acl.of(List.of(Principal.sourceGroup(ctx.tenantSlug(), SlackConnectorFactory.TYPE, channel))), true, null);
        } catch (SourceHttp.NotFound e) {
            return SourcePermissions.gone();
        }
    }

    private SourceDocument thread(String channel, Channel ch, JsonNode root, String domain, SyncContext ctx)
            throws ConnectorException {
        String ts = root.path("ts").asString();
        var messages = new ArrayList<JsonNode>();
        messages.add(root);
        if (root.path("reply_count").asInt(0) > 0) {
            String next = null;
            do {
                JsonNode page = call("conversations.replies", "channel=" + channel + "&ts=" + ts + "&limit=200"
                        + (next == null ? "" : "&cursor=" + SourceHttp.enc(next)));
                for (JsonNode m : page.path("messages")) {
                    if (!m.path("ts").asString().equals(ts)) {
                        messages.add(m);
                    }
                }
                next = page.path("has_more").asBoolean(false)
                        ? blankToNull(page.path("response_metadata").path("next_cursor").asString(null)) : null;
            } while (next != null);
        }
        BigDecimal version = new BigDecimal(ts);
        var text = new StringBuilder();
        for (JsonNode m : messages) {
            version = version.max(new BigDecimal(m.path("ts").asString(ts)));
            if (m.path("edited").hasNonNull("ts")) {
                version = version.max(new BigDecimal(m.path("edited").path("ts").asString()));
            }
            String who = m.path("user").asString(m.path("username").asString("unknown"));
            text.append(names.getOrDefault(who, who)).append(" (").append(fromTs(m.path("ts").asString(ts)))
                    .append("): ").append(m.path("text").asString("")).append('\n');
        }
        String first = root.path("text").asString("").replace('\n', ' ');
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("channel", channel);
        metadata.put("channelName", ch.name());
        metadata.put("private", ch.isPrivate());
        metadata.put("author", root.path("user").asString(""));
        metadata.put("replyCount", messages.size() - 1);
        var acl = Acl.of(List.of(Principal.sourceGroup(ctx.tenantSlug(), SlackConnectorFactory.TYPE, channel)));
        return new SourceDocument(channel + "/" + ts, version.movePointRight(6).longValue(),
                "#" + ch.name() + ": " + (first.length() > 80 ? first.substring(0, 80) + "…" : first),
                domain == null ? null : "https://" + domain + "/archives/" + channel + "/p" + ts.replace(".", ""),
                "slack_thread", fromTs(ts), metadata, acl,
                text.toString().getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8");
    }

    private JsonNode firstMessage(String channel, String ts) throws ConnectorException {
        JsonNode page = call("conversations.replies", "channel=" + channel + "&ts=" + ts + "&limit=1");
        JsonNode m = page.path("messages").path(0);
        return m.isMissingNode() || !ts.equals(m.path("ts").asString()) ? null : m;
    }

    private String domain() throws ConnectorException {
        String url = call("auth.test", "").path("url").asString(null);
        return url == null ? null : URI.create(url).getHost();
    }

    private boolean missingJoinScope;

    // false (and remembered) when the app wasn't granted channels:join; installs from before the scope was
    // requested keep working with the channels they were invited to
    private boolean join(String channel, String name) throws ConnectorException {
        if (missingJoinScope) {
            return false;
        }
        JsonNode r = http.postForm(api + "/conversations.join", Map.of("channel", channel), auth());
        if (r.path("ok").asBoolean(false)) {
            log.info("Joined #{} to read it", name);
            return true;
        }
        if ("missing_scope".equals(r.path("error").asString(""))) {
            missingJoinScope = true;
            return false;
        }
        check("conversations.join", r);
        return false;
    }

    private SourceHttp.Auth auth() {
        return "token".equals(def.config().get("authMode"))
                ? SourceHttp.Auth.bearer(new SourceHttp.TokenSource() {
                    @Override
                    public String token() throws ConnectorException {
                        return credentials.get("botToken")
                                .orElseThrow(() -> ConnectorException.permanent("secret 'botToken' is not set"));
                    }

                    @Override
                    public void invalidate() {
                    }
                })
                : SourceHttp.Auth.bearer(new SourceHttp.TokenSource() {
                    @Override
                    public String token() throws ConnectorException {
                        return credentials.accessToken();
                    }

                    @Override
                    public void invalidate() {
                        credentials.invalidateAccessToken();
                    }
                });
    }

    private JsonNode call(String method, String query) throws ConnectorException {
        return check(method, http.getJson(api + "/" + method + (query.isEmpty() ? "" : "?" + query), auth()));
    }

    private JsonNode check(String method, JsonNode r) throws ConnectorException {
        if (r.path("ok").asBoolean(false)) {
            return r;
        }
        String error = r.path("error").asString("unknown_error");
        switch (error) {
            case "invalid_auth", "not_authed", "token_revoked", "token_expired", "account_inactive" ->
                    throw ConnectorException.auth("Slack " + method + ": " + error);
            case "ratelimited" -> throw ConnectorException.rateLimited("Slack " + method + ": ratelimited", null);
            case "not_in_channel", "channel_not_found", "thread_not_found", "message_not_found" ->
                    throw new SourceHttp.NotFound("Slack " + method + ": " + error);
            case "missing_scope" -> throw ConnectorException.permanent("Slack " + method + ": missing scope "
                    + r.path("needed").asString("?") + " (reinstall the app with the scopes listed in the docs)");
            default -> throw ConnectorException.permanent("Slack " + method + ": " + error);
        }
    }

    private SyncCursor cursor(Cursor c) {
        return new SyncCursor(json.writeValueAsString(c));
    }

    static Instant fromTs(String ts) {
        BigDecimal d = new BigDecimal(ts);
        return Instant.ofEpochSecond(d.longValue(), d.remainder(BigDecimal.ONE).movePointRight(9).longValue());
    }

    static String toTs(Instant i) {
        return i.getEpochSecond() + "." + String.format("%06d", i.getNano() / 1000);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
