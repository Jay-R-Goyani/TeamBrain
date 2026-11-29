package com.teambrain.agents.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The action types agents may propose, what their payloads must look like, and the hash an
 * approval is bound to. Validation is strict and the same for a proposal, an edit and an approval:
 * only known fields, bounded lengths, closed value lists.
 */
public final class Payloads {

    public static class InvalidPayload extends RuntimeException {
        InvalidPayload(String message) {
            super(message);
        }
    }

    public record ActionType(String type, String targetSystem, String risk, String label) {
    }

    public static final ActionType JIRA = new ActionType("create_jira_issue", "jira", "medium", "Create a Jira issue");
    public static final ActionType SLACK = new ActionType("draft_slack_message", "slack", "low", "Draft a Slack message");
    static final List<ActionType> TYPES = List.of(JIRA, SLACK);

    private static final Set<String> PRIORITIES = Set.of("Lowest", "Low", "Medium", "High", "Highest");
    private static final Set<String> ISSUE_TYPES = Set.of("Task", "Bug", "Story");
    private static final Pattern PROJECT_KEY = Pattern.compile("[A-Z][A-Z0-9]{1,9}");
    private static final Pattern CHANNEL = Pattern.compile("#[a-z0-9][a-z0-9._-]{0,79}");

    private Payloads() {
    }

    public static ActionType type(String type) {
        return TYPES.stream().filter(t -> t.type().equals(type)).findFirst()
                .orElseThrow(() -> new InvalidPayload("unknown action type"));
    }

    /** The payload with every field checked and normalized; anything unexpected is an error, never dropped silently. */
    public static Map<String, Object> validate(String type, Map<String, Object> payload) {
        if (payload == null) {
            throw new InvalidPayload("payload is required");
        }
        var out = new LinkedHashMap<String, Object>();
        switch (type(type).type()) {
            case "create_jira_issue" -> {
                only(payload, Set.of("projectKey", "issueType", "summary", "description", "priority"));
                String key = text(payload, "projectKey", 10, false);
                if (key != null && !PROJECT_KEY.matcher(key).matches()) {
                    throw new InvalidPayload("projectKey must be 2-10 upper-case letters or digits");
                }
                out.put("projectKey", key);
                out.put("issueType", oneOf(payload, "issueType", ISSUE_TYPES, "Task"));
                out.put("summary", text(payload, "summary", 255, true));
                out.put("description", text(payload, "description", 8000, true));
                out.put("priority", oneOf(payload, "priority", PRIORITIES, "Medium"));
            }
            case "draft_slack_message" -> {
                only(payload, Set.of("channel", "text"));
                String channel = text(payload, "channel", 81, true);
                if (!CHANNEL.matcher(channel).matches()) {
                    throw new InvalidPayload("channel must look like #channel-name");
                }
                out.put("channel", channel);
                out.put("text", text(payload, "text", 4000, true));
            }
            default -> throw new InvalidPayload("unknown action type");
        }
        return out;
    }

    /** SHA-256 of the payload in canonical form (sorted keys), so the same content always hashes the same. */
    public static String hash(Map<String, Object> payload) {
        var canonical = new StringBuilder();
        new TreeMap<>(payload).forEach((k, v) -> canonical.append(k).append('=').append(v == null ? "" : v.toString())
                .append('\u0000'));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void only(Map<String, Object> payload, Set<String> fields) {
        for (String k : payload.keySet()) {
            if (!fields.contains(k)) {
                throw new InvalidPayload("unknown field " + k);
            }
        }
    }

    private static String text(Map<String, Object> payload, String field, int max, boolean required) {
        Object v = payload.get(field);
        String s = v == null ? null : v.toString().strip();
        if (s == null || s.isEmpty()) {
            if (required) {
                throw new InvalidPayload(field + " is required");
            }
            return null;
        }
        if (s.length() > max) {
            throw new InvalidPayload(field + " must be at most " + max + " characters");
        }
        return s;
    }

    private static String oneOf(Map<String, Object> payload, String field, Set<String> allowed, String fallback) {
        Object v = payload.get(field);
        String s = v == null || v.toString().isBlank() ? fallback : v.toString().strip();
        if (!allowed.contains(s)) {
            throw new InvalidPayload(field + " must be one of " + String.join(", ", allowed.stream().sorted().toList()));
        }
        return s;
    }
}
