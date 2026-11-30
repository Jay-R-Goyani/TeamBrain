package com.teambrain.connectors.kayzen;

import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorException;
import com.teambrain.connectors.spi.DeletedDocument;
import com.teambrain.connectors.spi.SourceDocument;
import com.teambrain.connectors.spi.SyncContext;
import com.teambrain.connectors.spi.SyncCursor;
import com.teambrain.connectors.spi.SyncPage;
import com.teambrain.connectors.support.Malformed;
import com.teambrain.permissions.Acl;
import com.teambrain.permissions.Principal;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Kayzen dataset as a source. Objects are read from objects/{documents,tickets,chats}.jsonl
 * in that order, one page at a time, without loading the files into memory.
 *
 * <p>Cursor: {@code {"fingerprint": <sha256 of the files>, "offset": n, "complete": bool}}.
 * When a pass completes and the files haven't changed since, the next sync is a no-op. When
 * they have changed, the next sync walks the files again; unchanged objects are recognised by
 * their version and cost nothing beyond reading the line.
 */
class KayzenConnector implements Connector {

    private static final Logger log = LoggerFactory.getLogger(KayzenConnector.class);

    static final List<String> FILES = List.of("documents.jsonl", "tickets.jsonl", "chats.jsonl");

    private final Path dir;
    private final int pageSize;
    private final JsonMapper json;

    KayzenConnector(Path dir, int pageSize, JsonMapper json) {
        this.dir = dir;
        this.pageSize = pageSize;
        this.json = json;
    }

    record Cursor(String fingerprint, long offset, boolean complete) {
    }

    @Override
    public SyncPage fetch(SyncCursor syncCursor, SyncContext context) throws ConnectorException {
        Path objects = dir.resolve("objects");
        for (String f : FILES) {
            if (!Files.isRegularFile(objects.resolve(f))) {
                throw new ConnectorException("Kayzen dataset not found at " + dir.toAbsolutePath()
                        + " (missing objects/" + f + "; run make kayzen-generate)", false);
            }
        }
        String fingerprint = fingerprint(objects);
        Cursor cursor = syncCursor.isStart() ? null : json.readValue(syncCursor.value(), Cursor.class);

        if (cursor != null && cursor.complete() && cursor.fingerprint().equals(fingerprint)) {
            return SyncPage.empty(syncCursor);
        }
        long offset = cursor != null && !cursor.complete() && cursor.fingerprint().equals(fingerprint)
                ? cursor.offset() : 0;

        var documents = new ArrayList<SourceDocument>();
        var deletions = new ArrayList<DeletedDocument>();
        var skipped = new ArrayList<String>();
        long line = 0;
        int taken = 0;
        boolean more = false;
        outer:
        for (String f : FILES) {
            try (BufferedReader reader = Files.newBufferedReader(objects.resolve(f), StandardCharsets.UTF_8)) {
                String row;
                while ((row = reader.readLine()) != null) {
                    if (row.isBlank()) {
                        continue;
                    }
                    if (line++ < offset) {
                        continue;
                    }
                    if (taken == pageSize) {
                        more = true;
                        break outer;
                    }
                    taken++;
                    JsonNode node = null;
                    try {
                        node = json.readTree(row);
                        read(node, f.replace(".jsonl", ""), context.tenantSlug(), documents, deletions);
                    } catch (RuntimeException e) {
                        // one bad line (truncated JSON, a missing field, a date that doesn't parse) is skipped
                        Malformed.skip(log, "kayzen", node == null ? null : node.path("id").asString(null), e,
                                skipped);
                    }
                }
            } catch (IOException e) {
                throw new ConnectorException("could not read " + f + ": " + e.getMessage(), true, e);
            }
        }
        long next = offset + taken;
        String nextCursor = json.writeValueAsString(new Cursor(fingerprint, next, !more));
        return new SyncPage(documents, deletions, new SyncCursor(nextCursor), more).withSkipped(skipped);
    }

    private static void read(JsonNode o, String collection, String tenant, List<SourceDocument> documents,
            List<DeletedDocument> deletions) {
        String id = o.get("id").asString();
        long version = o.get("version").asLong();
        if (o.path("deleted").asBoolean(false)) {
            deletions.add(new DeletedDocument(id, version));
            return;
        }
        Map<String, Object> metadata = new HashMap<>();
        o.path("metadata").properties().forEach(e -> metadata.put(e.getKey(), plain(e.getValue())));
        metadata.put("collection", collection);
        metadata.put("author", o.get("author").asString());
        metadata.put("created_at", o.get("created_at").asString());

        String title = o.get("title").asString();
        String markdown = "# " + title + "\n\n" + o.get("body").asString();
        documents.add(new SourceDocument(id, version, title, o.get("url").asString(), o.get("kind").asString(),
                Instant.parse(o.get("updated_at").asString()), metadata, acl(o.get("acl"), tenant),
                markdown.getBytes(StandardCharsets.UTF_8), "text/markdown; charset=utf-8"));
    }

    /** Source ACL ({"company": true} / {"groups": [...], "users": [...]}) to TeamBrain principals. */
    static Acl acl(JsonNode acl, String tenant) {
        var principals = new ArrayList<Principal>();
        if (acl.path("company").asBoolean(false)) {
            principals.add(Principal.allOf(tenant));
        }
        acl.path("groups").forEach(g -> principals.add(Principal.group(tenant, g.asString())));
        acl.path("users").forEach(u -> principals.add(Principal.user(tenant, u.asString())));
        return Acl.of(principals);
    }

    private static Object plain(JsonNode n) {
        if (n.isArray()) {
            var list = new ArrayList<Object>();
            n.forEach(x -> list.add(plain(x)));
            return list;
        }
        if (n.isNumber()) {
            return n.numberValue();
        }
        if (n.isBoolean()) {
            return n.asBoolean();
        }
        return n.asString();
    }

    private static String fingerprint(Path objects) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            for (String f : FILES) {
                try (InputStream in = new DigestInputStream(Files.newInputStream(objects.resolve(f)), digest)) {
                    while (in.read(buffer) != -1) {
                        // digest updates as we read
                    }
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
