package com.teambrain.connectors;

import com.teambrain.connectors.internal.ConnectorRepository;
import com.teambrain.connectors.internal.SecretStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/*
 * Change notifications. Verified, deduplicated, stored as ids to re-check, then a sync starts;
 * the payload itself is never stored or trusted. Slack: v0 HMAC of "v0:ts:body", 5 minute replay
 * window. Jira/Confluence: X-Hub-Signature sha256 HMAC of the body.
 */
@Service
public class Webhooks {

    private static final Logger log = LoggerFactory.getLogger(Webhooks.class);
    private static final Duration SLACK_MAX_AGE = Duration.ofMinutes(5);
    // one answer for every rejection (unknown connector, wrong type, no secret, bad or stale signature),
    // so a caller without the secret learns nothing about which connectors exist or what they are
    private static final Reply REJECTED = new Reply(401, "invalid webhook");

    public record Reply(int status, String body) {
    }

    private final ConnectorRepository connectors;
    private final SecretStore secrets;
    private final ConnectorService service;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final MeterRegistry meters;
    private final Clock clock;

    Webhooks(ConnectorRepository connectors, SecretStore secrets, ConnectorService service, JdbcClient jdbc,
            JsonMapper json, MeterRegistry meters, Clock clock) {
        this.connectors = connectors;
        this.secrets = secrets;
        this.service = service;
        this.jdbc = jdbc;
        this.json = json;
        this.meters = meters;
        this.clock = clock;
    }

    /** {@code headers} keys must be lower case. */
    public Reply receive(UUID connectorId, Map<String, String> headers, byte[] body) {
        var row = connectors.find(connectorId).orElse(null);
        if (row == null) {
            return count("unknown", REJECTED);
        }
        String type = row.definition().type();
        Reply reply = switch (type) {
            case "slack" -> slack(row.definition().id(), row.definition().tenantId(), headers, body);
            case "jira", "confluence" -> atlassian(row.definition().id(), row.definition().tenantId(), type, headers, body);
            default -> REJECTED;
        };
        return count(type, reply);
    }

    private Reply slack(UUID id, UUID tenantId, Map<String, String> headers, byte[] body) {
        String secret = secrets.get(id, "signingSecret").orElse(null);
        if (secret == null) {
            return REJECTED;
        }
        String ts = headers.get("x-slack-request-timestamp");
        String signature = headers.get("x-slack-signature");
        long seconds;
        try {
            seconds = Long.parseLong(ts);
        } catch (RuntimeException e) {
            return REJECTED;
        }
        if (Duration.between(Instant.ofEpochSecond(seconds), clock.instant()).abs().compareTo(SLACK_MAX_AGE) > 0) {
            return REJECTED;
        }
        String expected = "v0=" + hmac(secret, "v0:" + ts + ":" + new String(body, StandardCharsets.UTF_8));
        if (!constantTimeEquals(expected, signature)) {
            return REJECTED;
        }
        JsonNode payload = json.readTree(body);
        if ("url_verification".equals(payload.path("type").asString())) {
            return new Reply(200, payload.path("challenge").asString(""));
        }
        JsonNode event = payload.path("event");
        String eventId = payload.path("event_id").asString(null);
        if (eventId == null) {
            return new Reply(400, "no event_id");
        }
        var hints = new ArrayList<String>();
        String channel = event.path("channel").asString(event.path("item").path("channel").asString(null));
        String thread = firstNonBlank(event.path("thread_ts").asString(null),
                event.path("message").path("thread_ts").asString(null),
                event.path("previous_message").path("thread_ts").asString(null),
                event.path("message").path("ts").asString(null),
                event.path("deleted_ts").asString(null),
                event.path("ts").asString(null));
        if (channel != null && thread != null) {
            hints.add(channel + "/" + thread);
        } else if (channel != null) {
            hints.add("channel:" + channel);
        }
        return record(id, tenantId, eventId, "slack:" + event.path("type").asString("") + subtype(event), hints);
    }

    private Reply atlassian(UUID id, UUID tenantId, String type, Map<String, String> headers, byte[] body) {
        String secret = secrets.get(id, "webhookSecret").orElse(null);
        if (secret == null) {
            return REJECTED;
        }
        String expected = "sha256=" + hmac(secret, body);
        if (!constantTimeEquals(expected, headers.get("x-hub-signature"))) {
            return REJECTED;
        }
        JsonNode payload = json.readTree(body);
        String eventType = payload.path("webhookEvent").asString(payload.path("eventType").asString("unknown"));
        String key = headers.getOrDefault("x-atlassian-webhook-identifier", sha256(body));
        var hints = new ArrayList<String>();
        if ("jira".equals(type)) {
            String issueId = payload.path("issue").path("id").asString(null);
            if (issueId != null) {
                hints.add(issueId);
            }
        } else {
            String pageId = firstNonBlank(payload.path("page").path("id").asString(null),
                    payload.path("content").path("id").asString(null));
            if (pageId != null) {
                hints.add(pageId);
            }
        }
        return record(id, tenantId, key, type + ":" + eventType, hints);
    }

    private Reply record(UUID connectorId, UUID tenantId, String key, String eventType, List<String> hints) {
        int inserted = jdbc.sql("""
                INSERT INTO webhook_event (connector_id, tenant_id, event_key, event_type, hints)
                VALUES (?, ?, ?, ?, ?::jsonb) ON CONFLICT (connector_id, event_key) DO NOTHING
                """).params(connectorId, tenantId, key, eventType, json.writeValueAsString(hints)).update();
        if (inserted == 0) {
            return new Reply(200, "duplicate");
        }
        try {
            // best effort: if a sync is already running, the scheduler picks the hint up next tick
            service.startSync(connectorId, false, "webhook");
        } catch (ConnectorErrors.Conflict e) {
            log.debug("Webhook for {} queued: {}", connectorId, e.getMessage());
        }
        return new Reply(200, "ok");
    }

    private Reply count(String type, Reply reply) {
        meters.counter("teambrain.connector.webhooks", "type", type, "status", String.valueOf(reply.status())).increment();
        return reply;
    }

    private static String subtype(JsonNode event) {
        String s = event.path("subtype").asString(null);
        return s == null ? "" : "/" + s;
    }

    public static String hmac(String secret, String data) {
        return hmac(secret, data.getBytes(StandardCharsets.UTF_8));
    }

    public static String hmac(String secret, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        return actual != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }
}
