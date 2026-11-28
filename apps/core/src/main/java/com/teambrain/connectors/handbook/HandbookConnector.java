package com.teambrain.connectors.handbook;

import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorException;
import com.teambrain.connectors.spi.DeletedDocument;
import com.teambrain.connectors.spi.SourceDocument;
import com.teambrain.connectors.spi.SyncContext;
import com.teambrain.connectors.spi.SyncCursor;
import com.teambrain.connectors.spi.SyncPage;
import com.teambrain.permissions.Acl;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * Handbook pages from a git working copy. The cursor remembers the last fully synced commit,
 * so a sync only looks at files changed since then ({@code git diff}); if HEAD hasn't moved,
 * it's a no-op without reading any files.
 *
 * <p>Git has no per-file version number, so every page touched in a pass gets the same
 * version: the pass's start time in milliseconds (and always greater than the previous
 * pass's version). External ids are repository-relative paths, so they stay stable.
 *
 * <p>Every page is readable by the whole tenant: the handbook is public.
 */
class HandbookConnector implements Connector {

    private static final Logger log = LoggerFactory.getLogger(HandbookConnector.class);
    private static final Pattern FRONT_MATTER = Pattern.compile("\\A---\\r?\\n(.*?)\\r?\\n---\\r?\\n", Pattern.DOTALL);
    private static final Pattern HEADING = Pattern.compile("^#\\s+(.+)$", Pattern.MULTILINE);

    static final String REPOSITORY = "https://gitlab.com/gitlab-com/content-sites/handbook";
    static final String LICENSE = "CC BY-SA 4.0";

    record Settings(Path repo, String contentDir, String baseUrl, int pageSize, int maxFileBytes) {
    }

    /**
     * {@code commit}: last fully synced commit. {@code target}/{@code version}/{@code offset}:
     * the pass in progress (null target = none). {@code lastVersion}: version of the last pass.
     */
    record Cursor(String commit, String target, long version, int offset, long lastVersion) {
    }

    private final Settings settings;
    private final JsonMapper json;
    private final Clock clock;
    private final Git git;

    HandbookConnector(Settings settings, JsonMapper json, Clock clock) {
        this.settings = settings;
        this.json = json;
        this.clock = clock;
        this.git = new Git(settings.repo());
    }

    @Override
    public SyncPage fetch(SyncCursor syncCursor, SyncContext context) throws ConnectorException {
        git.requireRepository();
        String head = git.head();
        Cursor c = syncCursor.isStart() ? new Cursor(null, null, 0, 0, 0)
                : json.readValue(syncCursor.value(), Cursor.class);

        if (c.target() == null || !c.target().equals(head)) {
            // no pass in progress, or HEAD moved during one: (re)start a pass at HEAD
            if (c.target() == null && head.equals(c.commit())) {
                return SyncPage.empty(syncCursor);
            }
            long version = Math.max(clock.millis(), Math.max(c.lastVersion(), c.version()) + 1);
            c = new Cursor(c.commit(), head, version, 0, c.lastVersion());
        }

        List<Git.Change> changes = changes(c.commit(), c.target());
        int end = Math.min(changes.size(), c.offset() + settings.pageSize());
        var documents = new ArrayList<SourceDocument>();
        var deletions = new ArrayList<DeletedDocument>();
        for (Git.Change change : changes.subList(c.offset(), end)) {
            if (change.status() == 'D') {
                deletions.add(new DeletedDocument(change.path(), c.version()));
            } else {
                read(change.path(), c, context.tenantSlug()).ifPresent(documents::add);
            }
        }

        boolean more = end < changes.size();
        Cursor next = more ? new Cursor(c.commit(), c.target(), c.version(), end, c.lastVersion())
                : new Cursor(c.target(), null, 0, 0, c.version());
        return new SyncPage(documents, deletions, new SyncCursor(json.writeValueAsString(next)), more);
    }

    /** Markdown files to (re)read or delete, sorted so paging is stable. */
    private List<Git.Change> changes(String from, String to) throws ConnectorException {
        List<Git.Change> changes;
        if (from != null && git.hasCommit(from)) {
            changes = git.diff(from, to, settings.contentDir()).stream()
                    .filter(ch -> ch.status() == 'A' || ch.status() == 'M' || ch.status() == 'D').toList();
        } else {
            if (from != null) {
                // e.g. history rewritten; deletions since `from` can't be detected this time
                log.warn("Last synced commit {} is gone from the handbook clone; doing a full scan", from);
            }
            changes = git.listFiles(to, settings.contentDir()).stream().map(p -> new Git.Change('A', p)).toList();
        }
        return changes.stream()
                .filter(ch -> ch.path().endsWith(".md"))
                .sorted((a, b) -> a.path().compareTo(b.path()))
                .toList();
    }

    private java.util.Optional<SourceDocument> read(String relPath, Cursor c, String tenant) throws ConnectorException {
        Path file = settings.repo().resolve(relPath).normalize();
        if (!file.startsWith(settings.repo()) || !Files.isRegularFile(file)) {
            return java.util.Optional.empty();
        }
        try {
            if (Files.size(file) > settings.maxFileBytes()) {
                log.debug("Skipping {} (larger than {} bytes)", relPath, settings.maxFileBytes());
                return java.util.Optional.empty();
            }
            byte[] bytes = Files.readAllBytes(file);
            for (byte b : bytes) {
                if (b == 0) {
                    return java.util.Optional.empty(); // binary, not Markdown
                }
            }
            String text = new String(bytes, StandardCharsets.UTF_8);
            Map<String, String> front = frontMatter(text);
            String title = front.getOrDefault("title", heading(text, relPath));
            var metadata = new java.util.HashMap<String, Object>();
            metadata.put("path", relPath);
            metadata.put("commit", c.target());
            metadata.put("source_repository", REPOSITORY);
            metadata.put("license", LICENSE);
            if (front.containsKey("description")) {
                metadata.put("description", front.get("description"));
            }
            return java.util.Optional.of(new SourceDocument(relPath, c.version(), title, url(relPath, front),
                    "handbook_page", null, metadata, Acl.tenantWide(tenant), bytes,
                    "text/markdown; charset=utf-8"));
        } catch (IOException e) {
            throw new ConnectorException("could not read " + relPath + ": " + e.getMessage(), true, e);
        }
    }

    /** Flat key: value pairs from YAML front matter; enough for title/description/url. */
    static Map<String, String> frontMatter(String text) {
        Matcher m = FRONT_MATTER.matcher(text);
        var out = new java.util.HashMap<String, String>();
        if (!m.find()) {
            return out;
        }
        for (String line : m.group(1).split("\\r?\\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && !Character.isWhitespace(line.charAt(0))) {
                String value = line.substring(colon + 1).strip();
                if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                        || value.startsWith("'") && value.endsWith("'"))) {
                    value = value.substring(1, value.length() - 1);
                }
                if (!value.isEmpty()) {
                    out.put(line.substring(0, colon).strip(), value);
                }
            }
        }
        return out;
    }

    private static String heading(String text, String relPath) {
        Matcher m = HEADING.matcher(text);
        if (m.find()) {
            return m.group(1).strip();
        }
        String name = relPath.substring(relPath.lastIndexOf('/') + 1).replace(".md", "");
        return name.equals("_index") ? relPath : name.replace('-', ' ');
    }

    /** content/handbook/a/b.md -> {baseUrl}/handbook/a/b/ ; content/handbook/a/_index.md -> /handbook/a/ */
    String url(String relPath, Map<String, String> front) {
        String base = settings.baseUrl().replaceAll("/+$", "");
        if (front.containsKey("url")) {
            return base + "/" + front.get("url").replaceAll("^/+", "");
        }
        String path = relPath.startsWith("content/") ? relPath.substring("content/".length()) : relPath;
        path = path.replaceAll("(^|/)(_index|index)\\.md$", "$1").replaceAll("\\.md$", "/");
        return base + "/" + path;
    }
}
