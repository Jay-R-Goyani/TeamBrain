package com.teambrain.connectors.fakes;

import static com.teambrain.connectors.fakes.FakeApi.json;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** In-memory Slack Web API (the methods the connector calls) plus the OAuth v2 token exchange. */
public final class FakeSlack {

    public static final class User {
        public String id;
        public String email;
        public boolean deleted;
        public boolean bot;
        public boolean guest;
    }

    public static final class Message {
        public String ts;
        public String user;
        public String text;
        public String editedTs;
        public List<Message> replies = new ArrayList<>();
    }

    public static final class Channel {
        public String id;
        public String name;
        public boolean isPrivate;
        public boolean botIsMember = true;
        public List<String> members = new ArrayList<>();
        public List<Message> messages = new ArrayList<>();
    }

    public final Map<String, User> users = new LinkedHashMap<>();
    public final Map<String, Channel> channels = new LinkedHashMap<>();
    public String token = "xoxb-test-token";
    // whether the installed app was granted channels:join
    public boolean canJoin = true;
    public final AtomicInteger rateLimitNext = new AtomicInteger();

    public User user(String id, String email) {
        var u = new User();
        u.id = id;
        u.email = email;
        users.put(id, u);
        return u;
    }

    public Channel channel(String id, String name, boolean isPrivate, String... members) {
        var c = new Channel();
        c.id = id;
        c.name = name;
        c.isPrivate = isPrivate;
        c.members.addAll(List.of(members));
        channels.put(id, c);
        return c;
    }

    public static Message message(String ts, String user, String text) {
        var m = new Message();
        m.ts = ts;
        m.user = user;
        m.text = text;
        return m;
    }

    private static Map<String, Object> render(Message m, boolean root) {
        var out = new LinkedHashMap<String, Object>();
        out.put("type", "message");
        out.put("ts", m.ts);
        out.put("user", m.user);
        out.put("text", m.text);
        if (m.editedTs != null) {
            out.put("edited", Map.of("ts", m.editedTs, "user", m.user));
        }
        if (root && !m.replies.isEmpty()) {
            out.put("thread_ts", m.ts);
            out.put("reply_count", m.replies.size());
        }
        return out;
    }

    public void install(FakeApi api) {
        api.on("POST", "/slack/api/oauth.v2.access", r -> "good-code".equals(r.q("code"))
                ? json(Map.of("ok", true, "access_token", token, "token_type", "bot", "team", Map.of("id", "T1")))
                : json(Map.of("ok", false, "error", "invalid_code")));
        api.on("GET", "/slack/api/auth.test", r -> call(r, () -> Map.of("url", "https://kayzen-test.slack.com/",
                "team", "Kayzen", "user", "teambrain", "team_id", "T1")));
        api.on("GET", "/slack/api/users.list", r -> call(r, () -> Map.of("members", users.values().stream()
                .map(u -> Map.of("id", u.id, "name", u.id, "deleted", u.deleted, "is_bot", u.bot,
                        "is_restricted", u.guest, "profile", u.email == null ? Map.of("real_name", u.id)
                                : Map.of("email", u.email, "real_name", "Name " + u.id))).toList(),
                "response_metadata", Map.of("next_cursor", ""))));
        api.on("GET", "/slack/api/conversations.list", r -> call(r, () -> {
            boolean withPrivate = r.q("types").contains("private_channel");
            return Map.of("channels", channels.values().stream().filter(c -> withPrivate || !c.isPrivate)
                    .map(c -> Map.of("id", c.id, "name", c.name, "is_private", c.isPrivate, "is_member", c.botIsMember))
                    .toList(), "response_metadata", Map.of("next_cursor", ""));
        }));
        api.on("GET", "/slack/api/conversations.info", r -> call(r, () -> {
            var c = channels.get(r.q("channel"));
            if (c == null) {
                return Map.of("ok", false, "error", "channel_not_found");
            }
            return Map.of("channel", Map.of("id", c.id, "name", c.name, "is_private", c.isPrivate,
                    "is_member", c.botIsMember, "is_im", false, "is_mpim", false));
        }));
        api.on("POST", "/slack/api/conversations.join", r -> call(r, () -> {
            var c = channels.get(r.q("channel"));
            if (!canJoin) {
                return Map.of("ok", false, "error", "missing_scope", "needed", "channels:join");
            }
            if (c == null || c.isPrivate) {
                return Map.of("ok", false, "error", c == null ? "channel_not_found" : "method_not_supported_for_channel_type");
            }
            c.botIsMember = true;
            return Map.of("channel", Map.of("id", c.id, "name", c.name));
        }));
        api.on("GET", "/slack/api/conversations.members", r -> call(r, () -> {
            var c = channels.get(r.q("channel"));
            return Map.of("members", c.members, "response_metadata", Map.of("next_cursor", ""));
        }));
        api.on("GET", "/slack/api/conversations.history", r -> call(r, () -> {
            var c = channels.get(r.q("channel"));
            if (c == null || !c.botIsMember) {
                return Map.of("ok", false, "error", "not_in_channel");
            }
            BigDecimal oldest = new BigDecimal(r.q("oldest"));
            int limit = Integer.parseInt(r.q("limit"));
            int offset = r.q("cursor") == null ? 0 : Integer.parseInt(r.q("cursor"));
            var matching = c.messages.stream().filter(m -> new BigDecimal(m.ts).compareTo(oldest) > 0).toList();
            var page = matching.subList(Math.min(offset, matching.size()), Math.min(offset + limit, matching.size()));
            boolean more = offset + limit < matching.size();
            return Map.of("messages", page.stream().map(m -> render(m, true)).toList(), "has_more", more,
                    "response_metadata", Map.of("next_cursor", more ? String.valueOf(offset + limit) : ""));
        }));
        api.on("GET", "/slack/api/conversations.replies", r -> call(r, () -> {
            var c = channels.get(r.q("channel"));
            var root = c == null ? null : c.messages.stream().filter(m -> m.ts.equals(r.q("ts"))).findFirst().orElse(null);
            if (root == null) {
                return Map.of("ok", false, "error", "thread_not_found");
            }
            var all = new ArrayList<Map<String, Object>>();
            all.add(render(root, true));
            root.replies.forEach(m -> {
                var reply = render(m, false);
                reply.put("thread_ts", root.ts);
                all.add(reply);
            });
            return Map.of("messages", all, "has_more", false);
        }));
    }

    private FakeApi.Response call(FakeApi.Request r, Supplier<Map<String, Object>> body) {
        if (!("Bearer " + token).equals(r.header("Authorization"))) {
            return json(Map.of("ok", false, "error", "invalid_auth"));
        }
        if (rateLimitNext.get() > 0 && rateLimitNext.decrementAndGet() >= 0) {
            return FakeApi.text(429, "{}", Map.of("Retry-After", "0", "Content-Type", "application/json"));
        }
        var b = new LinkedHashMap<String, Object>(body.get());
        b.putIfAbsent("ok", true);
        return json(b);
    }
}
