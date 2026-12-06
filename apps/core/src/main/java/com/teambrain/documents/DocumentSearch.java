package com.teambrain.documents;

import com.pgvector.PGvector;
import com.teambrain.permissions.AccessPrincipals;
import com.teambrain.permissions.EffectivePrincipals;
import com.teambrain.permissions.UserRef;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Permission-aware retrieval over chunks: the early filter for search and answers. Every query
 * resolves the user's principals itself (callers can't pass principals in), filters by tenant and
 * joins the live document's ACL inside SQL, so a chunk the user can't read never leaves the
 * database. Callers still run {@link DocumentAccess#canRead} on what they return.
 */
@Service
public class DocumentSearch {

    // the conditions every retrieval query shares; :t and :p are the tenant and the user's principals
    private static final String READABLE = """
            d.tenant_id = :t AND d.deleted_at IS NULL AND d.permission_state = 'complete'
            AND d.acl ??| CAST(:p AS text[])
            AND (cardinality(CAST(:sources AS text[])) = 0 OR d.source = ANY(CAST(:sources AS text[])))
            AND (cardinality(CAST(:types AS text[])) = 0 OR d.doc_type = ANY(CAST(:types AS text[])))
            AND (CAST(:after AS timestamptz) IS NULL OR d.source_updated_at >= CAST(:after AS timestamptz))
            AND (CAST(:before AS timestamptz) IS NULL OR d.source_updated_at < CAST(:before AS timestamptz))
            AND (CAST(:author AS text) IS NULL OR lower(d.metadata ->> 'author') = lower(CAST(:author AS text)))
            """;

    // chunk queries also pin the chunk to the tenant (the foreign key already does; this keeps the
    // tenant in every predicate)
    private static final String READABLE_CHUNK = "c.tenant_id = :t AND " + READABLE;

    private final JdbcClient jdbc;
    private final AccessPrincipals principals;
    private final TransactionTemplate tx;

    DocumentSearch(JdbcClient jdbc, AccessPrincipals principals, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.principals = principals;
        this.tx = tx;
    }

    /** One matching chunk; {@code score} is the retriever's own (text rank or cosine similarity). */
    public record ChunkHit(UUID documentId, UUID chunkId, int ordinal, double score) {
    }

    public List<ChunkHit> keyword(UserRef user, String query, SearchFilters filters, int limit) {
        var params = params(user, filters);
        if (params == null || query == null || query.isBlank()) {
            return List.of();
        }
        params.addValue("q", query).addValue("limit", limit);
        List<ChunkHit> hits = tx.execute(s -> {
            // After five executions of a prepared statement PostgreSQL may switch to a generic plan. Without
            // the query text it can't estimate the match, and on a large tenant it picked a nested loop that
            // re-ran the full-text index scan once per readable document: 15.6 s instead of 79 ms
            // (held-out evaluation, 59k chunks). Always plan with the actual values.
            jdbc.sql("SET LOCAL plan_cache_mode = force_custom_plan").update();
            // websearch syntax: quotes for phrases, "or", "-word"; an empty tsquery matches nothing
            return jdbc.sql("""
                    SELECT c.document_id, c.id, c.ordinal, ts_rank_cd(c.search_tsv, q.query, 32) AS score
                    FROM chunk c JOIN document d ON d.id = c.document_id,
                         LATERAL (SELECT websearch_to_tsquery('english', :q) AS query) q
                    WHERE c.search_tsv @@ q.query AND
                    """ + READABLE_CHUNK + """
                    ORDER BY score DESC, c.id LIMIT :limit""")
                    .paramSource(params)
                    .query(DocumentSearch::hit).list();
        });
        return hits == null ? List.of() : hits;
    }

    /**
     * Nearest readable chunks. First the HNSW index gives the tenant's nearest chunks (over-fetched),
     * then the ACL and filters are applied to those; when that leaves too few (users who can read
     * little), an exact search over just the readable chunks runs instead, which is fast precisely
     * because there are few of them. Both steps keep the permission predicate in SQL.
     */
    public List<ChunkHit> semantic(UserRef user, float[] vector, String model, SearchFilters filters, int limit) {
        var params = params(user, filters);
        if (params == null || vector == null) {
            return List.of();
        }
        int fetch = Math.max(limit * 8, 400);
        params.addValue("v", new PGvector(vector)).addValue("model", model).addValue("limit", limit)
                .addValue("fetch", fetch);
        List<ChunkHit> hits = tx.execute(s -> {
            jdbc.sql("SET LOCAL hnsw.iterative_scan = relaxed_order").update();
            jdbc.sql("SET LOCAL hnsw.ef_search = 400").update();
            var approx = jdbc.sql("""
                    WITH nearest AS MATERIALIZED (
                        SELECT c.id, c.document_id, c.ordinal, c.embedding <=> :v AS distance FROM chunk c
                        WHERE c.tenant_id = :t AND c.embedding_model = :model
                        ORDER BY c.embedding <=> :v LIMIT :fetch)
                    SELECT c.document_id, c.id, c.ordinal, 1 - c.distance AS score
                    FROM nearest c JOIN document d ON d.id = c.document_id
                    WHERE
                    """ + READABLE + """
                    ORDER BY c.distance LIMIT :limit""")
                    .paramSource(params)
                    .query(DocumentSearch::hit).list();
            if (approx.size() >= limit) {
                return approx;
            }
            return jdbc.sql("""
                    SELECT c.document_id, c.id, c.ordinal, 1 - (c.embedding <=> :v) AS score
                    FROM chunk c JOIN document d ON d.id = c.document_id
                    WHERE c.embedding_model = :model AND
                    """ + READABLE_CHUNK + """
                    ORDER BY c.embedding <=> :v LIMIT :limit""")
                    .paramSource(params)
                    .query(DocumentSearch::hit).list();
        });
        var sorted = new ArrayList<>(hits == null ? List.of() : hits);
        sorted.sort(Comparator.comparingDouble(ChunkHit::score).reversed());
        return sorted;
    }

    /** Metadata of readable documents, for result rendering. Unreadable ids are simply missing. */
    public record DocumentInfo(UUID id, String source, String externalId, String title, String url, String docType,
            Instant updatedAt, String author) {
    }

    public Map<UUID, DocumentInfo> documents(UserRef user, Collection<UUID> ids) {
        var params = params(user, SearchFilters.none());
        if (params == null || ids.isEmpty()) {
            return Map.of();
        }
        params.addValue("ids", List.copyOf(ids));
        var out = new LinkedHashMap<UUID, DocumentInfo>();
        jdbc.sql("""
                SELECT d.id, d.source, d.external_id, d.title, d.url, d.doc_type, d.source_updated_at,
                       coalesce(d.metadata ->> 'author', d.metadata ->> 'owner') AS author
                FROM document d
                WHERE d.id IN (:ids) AND
                """ + READABLE)
                .paramSource(params)
                .query(rs -> {
                    var info = new DocumentInfo(rs.getObject("id", UUID.class), rs.getString("source"),
                            rs.getString("external_id"), rs.getString("title"), rs.getString("url"),
                            rs.getString("doc_type"), instant(rs, "source_updated_at"), rs.getString("author"));
                    out.put(info.id(), info);
                });
        return out;
    }

    /** A chunk's text, plus a highlighted excerpt for {@code query} if given. Readable chunks only. */
    public record Passage(UUID chunkId, UUID documentId, int ordinal, String heading, String content, String highlight) {
    }

    public Map<UUID, Passage> passages(UserRef user, Collection<UUID> chunkIds, String query) {
        var params = params(user, SearchFilters.none());
        if (params == null || chunkIds.isEmpty()) {
            return Map.of();
        }
        params.addValue("ids", List.copyOf(chunkIds)).addValue("q", query == null ? "" : query);
        var out = new LinkedHashMap<UUID, Passage>();
        jdbc.sql("""
                SELECT c.id, c.document_id, c.ordinal, c.heading, c.content,
                       ts_headline('english', c.content, websearch_to_tsquery('english', :q),
                           'StartSel=[[, StopSel=]], MaxWords=40, MinWords=15, MaxFragments=2, FragmentDelimiter=" … "')
                           AS highlight
                FROM chunk c JOIN document d ON d.id = c.document_id
                WHERE c.id IN (:ids) AND
                """ + READABLE_CHUNK)
                .paramSource(params)
                .query(rs -> {
                    var p = new Passage(rs.getObject("id", UUID.class), rs.getObject("document_id", UUID.class),
                            rs.getInt("ordinal"), rs.getString("heading"), rs.getString("content"),
                            rs.getString("highlight"));
                    out.put(p.chunkId(), p);
                });
        return out;
    }

    /** A passage by its place in a document (graph evidence points at passages this way). */
    public record PassageRef(UUID documentId, int ordinal) {
    }

    /** Readable passages for the given references; unreadable or missing ones are simply absent. */
    public Map<PassageRef, Passage> passagesAt(UserRef user, Collection<PassageRef> refs) {
        var params = params(user, SearchFilters.none());
        if (params == null || refs.isEmpty()) {
            return Map.of();
        }
        var list = List.copyOf(refs);
        params.addValue("docs", list.stream().map(PassageRef::documentId).toArray(UUID[]::new))
                .addValue("ordinals", list.stream().map(PassageRef::ordinal).toArray(Integer[]::new));
        var out = new LinkedHashMap<PassageRef, Passage>();
        jdbc.sql("""
                SELECT c.id, c.document_id, c.ordinal, c.heading, c.content
                FROM unnest(CAST(:docs AS uuid[]), CAST(:ordinals AS int[])) AS r(document_id, ordinal)
                JOIN chunk c ON c.document_id = r.document_id AND c.ordinal = r.ordinal
                JOIN document d ON d.id = c.document_id
                WHERE
                """ + READABLE_CHUNK)
                .paramSource(params)
                .query(rs -> {
                    var p = new Passage(rs.getObject("id", UUID.class), rs.getObject("document_id", UUID.class),
                            rs.getInt("ordinal"), rs.getString("heading"), rs.getString("content"), null);
                    out.put(new PassageRef(p.documentId(), p.ordinal()), p);
                });
        return out;
    }

    /** All passages of one readable document, in order (document preview). */
    public List<Passage> documentPassages(UserRef user, UUID documentId, int limit) {
        var params = params(user, SearchFilters.none());
        if (params == null) {
            return List.of();
        }
        params.addValue("doc", documentId).addValue("limit", limit);
        return jdbc.sql("""
                SELECT c.id, c.document_id, c.ordinal, c.heading, c.content FROM chunk c
                JOIN document d ON d.id = c.document_id
                WHERE c.document_id = :doc AND
                """ + READABLE_CHUNK + """
                ORDER BY c.ordinal LIMIT :limit""")
                .paramSource(params)
                .query((rs, n) -> new Passage(rs.getObject("id", UUID.class), rs.getObject("document_id", UUID.class),
                        rs.getInt("ordinal"), rs.getString("heading"), rs.getString("content"), null))
                .list();
    }

    public record Suggestion(UUID documentId, String title) {
    }

    /**
     * The closest word in the company's documents for each query word that occurs in none of them:
     * two swapped letters first ("levae" -> "leave", the commonest typo, which plain edit distance counts
     * as two edits), then at most one edit for short words and two for longer ones; ties go to the more
     * common word. Only for widening a search internally: nothing is returned to a reader as such, and
     * whatever the corrected search finds still passes their permission checks.
     */
    public Map<String, String> spellings(UserRef user, Collection<String> words) {
        var candidates = words.stream().filter(w -> w.length() >= 4 && w.length() <= 30 && w.chars().allMatch(Character::isLetter))
                .map(w -> w.toLowerCase(Locale.ROOT)).distinct().toList();
        if (candidates.isEmpty()) {
            return Map.of();
        }
        var known = new HashSet<>(jdbc.sql("SELECT word FROM search_word WHERE tenant_id = :t AND word IN (:words)")
                .param("t", user.tenantId()).param("words", candidates).query(String.class).list());
        var out = new LinkedHashMap<String, String>();
        for (String w : candidates) {
            if (known.contains(w)) {
                continue;
            }
            var swapped = new ArrayList<String>();
            for (int i = 0; i + 1 < w.length(); i++) {
                char[] c = w.toCharArray();
                char x = c[i];
                c[i] = c[i + 1];
                c[i + 1] = x;
                swapped.add(new String(c));
            }
            var swap = jdbc.sql("""
                    SELECT word FROM search_word WHERE tenant_id = :t AND word IN (:words)
                    ORDER BY documents DESC, word LIMIT 1""")
                    .param("t", user.tenantId()).param("words", swapped).query(String.class).optional();
            if (swap.isPresent()) {
                out.put(w, swap.get());
                continue;
            }
            int edits = w.length() <= 4 ? 1 : 2;
            jdbc.sql("""
                    SELECT word FROM search_word
                    WHERE tenant_id = :t AND length(word) BETWEEN :min AND :max
                      AND levenshtein_less_equal(word, :w, :edits) <= :edits
                    ORDER BY levenshtein(word, :w), documents DESC, word LIMIT 1""")
                    .param("t", user.tenantId()).param("min", w.length() - edits).param("max", w.length() + edits)
                    .param("w", w).param("edits", edits)
                    .query(String.class).optional().ifPresent(c -> out.put(w, c));
        }
        return out;
    }

    /** Readable documents whose title starts with (or contains) the prefix, for typeahead. */
    public List<Suggestion> titleSuggestions(UserRef user, String prefix, int limit) {
        var params = params(user, SearchFilters.none());
        if (params == null || prefix == null || prefix.isBlank()) {
            return List.of();
        }
        String escaped = prefix.strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        params.addValue("starts", escaped + "%").addValue("contains", "%" + escaped + "%").addValue("limit", limit);
        return jdbc.sql("""
                SELECT id, title FROM (
                    SELECT DISTINCT ON (d.title) d.id, d.title, d.title ILIKE :starts ESCAPE '\\' AS starts
                    FROM document d
                    WHERE d.title ILIKE :contains ESCAPE '\\' AND
                """ + READABLE + """
                ) x ORDER BY starts DESC, length(title), title LIMIT :limit""")
                .paramSource(params)
                .query((rs, n) -> new Suggestion(rs.getObject("id", UUID.class), rs.getString("title"))).list();
    }

    /** What the filters can offer this user: values present in documents they can read. */
    public record Facets(List<String> sources, List<String> docTypes, List<String> authors) {
    }

    /**
     * Facets aggregate many documents, so they can't be late-checked one by one; instead only
     * documents whose permissions were confirmed within {@code maxStaleness} count (the same
     * freshness the late check requires before it would show them without asking the source).
     */
    public Facets facets(UserRef user, Duration maxStaleness) {
        var params = params(user, SearchFilters.none());
        if (params == null) {
            return new Facets(List.of(), List.of(), List.of());
        }
        params.addValue("fresh", Timestamp.from(Instant.now().minus(maxStaleness)));
        String base = """
                 FROM document d LEFT JOIN sync_cursor sc ON sc.connector_id = d.connector_id
                WHERE greatest(d.acl_observed_at, sc.permissions_synced_at) >= :fresh AND\s""" + READABLE;
        return new Facets(
                jdbc.sql("SELECT DISTINCT d.source" + base + " ORDER BY 1").paramSource(params).query(String.class).list(),
                jdbc.sql("SELECT DISTINCT d.doc_type" + base + " AND d.doc_type IS NOT NULL ORDER BY 1").paramSource(params)
                        .query(String.class).list(),
                jdbc.sql("SELECT DISTINCT d.metadata ->> 'author'" + base + " AND d.metadata ?? 'author' ORDER BY 1 LIMIT 200")
                        .paramSource(params).query(String.class).list());
    }

    // --- counting ("how many open high-priority tickets…") ---------------------------------------

    /**
     * Fields a count may filter or group on: metadata the sources share (Kayzen and Jira tickets carry
     * status/priority/team/project/...), the source and the document type. Values compare case-insensitively.
     */
    public static final Map<String, String> COUNT_FIELDS = Map.of(
            "status", "lower(d.metadata ->> 'status')",
            "priority", "lower(d.metadata ->> 'priority')",
            "team", "lower(d.metadata ->> 'team')",
            "project", "lower(d.metadata ->> 'project')",
            "issueType", "lower(d.metadata ->> 'issueType')",
            "assignee", "lower(d.metadata ->> 'assignee')",
            "author", "lower(d.metadata ->> 'author')",
            "source", "d.source",
            "docType", "d.doc_type");

    // when the item was created at its source (ticket created), else when it last changed
    private static final String CREATED = """
            coalesce(
              CASE WHEN d.metadata ->> 'created_at' ~ '^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}'
                   THEN left(d.metadata ->> 'created_at', 19)::timestamp AT TIME ZONE 'UTC' END,
              CASE WHEN d.metadata ->> 'created' ~ '^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}'
                   THEN left(d.metadata ->> 'created', 19)::timestamp AT TIME ZONE 'UTC' END,
              d.source_updated_at)""";

    /**
     * What to count. {@code where}: field → any of these values. {@code text}: every word must occur in
     * the document (title or text). {@code groupBy}: a {@link #COUNT_FIELDS} key, or null for a total.
     */
    public record CountQuery(List<String> docTypes, Map<String, List<String>> where, Instant createdAfter,
            Instant createdBefore, String text, String groupBy) {

        public CountQuery {
            docTypes = docTypes == null ? List.of() : List.copyOf(docTypes);
            where = where == null ? Map.of() : Map.copyOf(where);
            text = text == null || text.isBlank() ? null : text.strip();
            for (String field : where.keySet()) {
                if (!COUNT_FIELDS.containsKey(field)) {
                    throw new IllegalArgumentException("can't count by " + field);
                }
            }
            if (groupBy != null && !COUNT_FIELDS.containsKey(groupBy)) {
                throw new IllegalArgumentException("can't group by " + groupBy);
            }
        }
    }

    /** A matching document whose permissions must be confirmed (late check) before it counts. */
    public record CountCandidate(UUID documentId, String group) {
    }

    /** Counts per group of matching documents whose permissions are fresh (they need no late check). */
    public Map<String, Long> countFresh(UserRef user, CountQuery q, Duration maxStaleness) {
        var params = countParams(user, q, maxStaleness);
        var out = new LinkedHashMap<String, Long>();
        if (params == null) {
            return out;
        }
        String group = q.groupBy() == null ? "''" : "coalesce(" + COUNT_FIELDS.get(q.groupBy()) + ", '')";
        jdbc.sql("SELECT " + group + " AS g, count(*) FROM document d LEFT JOIN sync_cursor sc ON sc.connector_id = d.connector_id"
                + " WHERE " + countWhere(q) + " AND greatest(d.acl_observed_at, sc.permissions_synced_at) >= :fresh"
                + " GROUP BY 1 ORDER BY 2 DESC, 1")
                .paramSource(params).query(rs -> {
                    out.put(rs.getString(1), rs.getLong(2));
                });
        return out;
    }

    /** Matching documents with stale permissions, at most {@code limit} (most recent first). */
    public List<CountCandidate> countStale(UserRef user, CountQuery q, Duration maxStaleness, int limit) {
        var params = countParams(user, q, maxStaleness);
        if (params == null) {
            return List.of();
        }
        params.addValue("limit", limit);
        String group = q.groupBy() == null ? "''" : "coalesce(" + COUNT_FIELDS.get(q.groupBy()) + ", '')";
        return jdbc.sql("SELECT d.id, " + group + " FROM document d LEFT JOIN sync_cursor sc ON sc.connector_id = d.connector_id"
                + " WHERE " + countWhere(q)
                + " AND coalesce(greatest(d.acl_observed_at, sc.permissions_synced_at) < :fresh, true)"
                + " ORDER BY d.source_updated_at DESC NULLS LAST, d.id LIMIT :limit")
                .paramSource(params)
                .query((rs, n) -> new CountCandidate(rs.getObject(1, UUID.class), rs.getString(2))).list();
    }

    /** The most recent matching documents (fresh or not; the caller late-checks them), for examples. */
    public List<UUID> countExamples(UserRef user, CountQuery q, int limit) {
        var params = countParams(user, q, Duration.ZERO);
        if (params == null) {
            return List.of();
        }
        params.addValue("limit", limit);
        return jdbc.sql("SELECT d.id FROM document d WHERE " + countWhere(q)
                + " ORDER BY " + CREATED + " DESC, d.id LIMIT :limit").paramSource(params).query(UUID.class).list();
    }

    private String countWhere(CountQuery q) {
        var sql = new StringBuilder(READABLE);
        int i = 0;
        for (var e : q.where().entrySet()) {
            String param = "CAST(:w" + i++ + " AS text[])";
            if (e.getKey().equals("status")) {
                // Jira's own status names differ per company; its status category (new / indeterminate / done) doesn't
                sql.append(" AND (").append(COUNT_FIELDS.get("status")).append(" = ANY(").append(param).append(")")
                        .append(" OR CASE d.metadata ->> 'statusCategory' WHEN 'new' THEN 'open'")
                        .append(" WHEN 'indeterminate' THEN 'in progress' WHEN 'done' THEN 'done' END = ANY(")
                        .append(param).append("))");
            } else {
                sql.append(" AND ").append(COUNT_FIELDS.get(e.getKey())).append(" = ANY(").append(param).append(")");
            }
        }
        if (q.createdAfter() != null) {
            sql.append(" AND ").append(CREATED).append(" >= CAST(:createdAfter AS timestamptz)");
        }
        if (q.createdBefore() != null) {
            sql.append(" AND ").append(CREATED).append(" < CAST(:createdBefore AS timestamptz)");
        }
        if (q.text() != null) {
            sql.append("""
                     AND (to_tsvector('english', coalesce(d.title, '')) @@ websearch_to_tsquery('english', :text)
                          OR EXISTS (SELECT 1 FROM chunk c WHERE c.tenant_id = :t AND c.document_id = d.id
                                     AND c.search_tsv @@ websearch_to_tsquery('english', :text)))""");
        }
        return sql.toString();
    }

    private MapSqlParameterSource countParams(UserRef user, CountQuery q, Duration maxStaleness) {
        var params = params(user, new SearchFilters(List.of(), q.docTypes(), null, null, null));
        if (params == null) {
            return null;
        }
        int i = 0;
        for (var e : q.where().entrySet()) {
            params.addValue("w" + i++, e.getValue().stream().map(v -> v.toLowerCase(Locale.ROOT)).toArray(String[]::new));
        }
        params.addValue("createdAfter", q.createdAfter() == null ? null : Timestamp.from(q.createdAfter()));
        params.addValue("createdBefore", q.createdBefore() == null ? null : Timestamp.from(q.createdBefore()));
        params.addValue("text", q.text());
        params.addValue("fresh", Timestamp.from(Instant.now().minus(maxStaleness)));
        return params;
    }

    // null when the user is inactive/unknown: every query then returns nothing
    private MapSqlParameterSource params(UserRef user, SearchFilters f) {
        EffectivePrincipals who = principals.principalsOf(user);
        if (!who.active() || who.principals().isEmpty()) {
            return null;
        }
        return new MapSqlParameterSource()
                .addValue("t", user.tenantId())
                .addValue("p", who.principals().toArray(String[]::new))
                .addValue("sources", f.sources().toArray(String[]::new))
                .addValue("types", f.docTypes().toArray(String[]::new))
                .addValue("after", f.updatedAfter() == null ? null : Timestamp.from(f.updatedAfter()))
                .addValue("before", f.updatedBefore() == null ? null : Timestamp.from(f.updatedBefore()))
                .addValue("author", f.author());
    }

    private static ChunkHit hit(ResultSet rs, int n) throws SQLException {
        return new ChunkHit(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3), rs.getDouble(4));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }
}
