package com.teambrain.graph.internal;

import com.teambrain.graph.EntityType;
import com.teambrain.graph.EvidenceKind;
import com.teambrain.graph.Relation;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The graph tables. Nothing here knows who is asking: rows come back with the ids of the
 * documents behind them, and callers decide what a user may see by checking those documents.
 */
@Repository
public class GraphRepository {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    GraphRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Entity(UUID id, EntityType type, String name, String key, UUID appUserId, Map<String, Object> attributes) {
    }

    public record Evidence(UUID documentId, Integer passage, EvidenceKind kind, String snippet, double weight,
            Instant observedAt) {
    }

    public record Edge(UUID id, UUID sourceId, Relation relation, UUID targetId, List<Evidence> evidence) {
    }

    // ---- writes ----------------------------------------------------------------------------

    /** Finds or creates the entity. Directory entities (people, teams) take the latest name and profile. */
    public UUID entity(UUID tenantId, EntityType type, String key, String name, UUID appUserId,
            Map<String, Object> attributes) {
        return jdbc.sql("""
                INSERT INTO graph_entity (tenant_id, type, key, name, app_user_id, attributes)
                VALUES (?, ?, ?, ?, ?, ?::jsonb)
                ON CONFLICT (tenant_id, type, key) DO UPDATE SET
                    name = CASE WHEN graph_entity.type IN ('PERSON', 'TEAM') THEN EXCLUDED.name ELSE graph_entity.name END,
                    attributes = CASE WHEN graph_entity.type IN ('PERSON', 'TEAM') THEN EXCLUDED.attributes
                                      ELSE graph_entity.attributes END,
                    updated_at = now()
                RETURNING id""")
                .params(tenantId, type.name(), key, name, appUserId, json.writeValueAsString(attributes))
                .query(UUID.class).single();
    }

    public void alias(UUID tenantId, UUID entityId, String alias) {
        jdbc.sql("INSERT INTO graph_alias (tenant_id, entity_id, alias) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                .params(tenantId, entityId, alias.strip().toLowerCase(Locale.ROOT)).update();
    }

    public UUID edge(UUID tenantId, UUID sourceId, Relation relation, UUID targetId) {
        return jdbc.sql("""
                INSERT INTO graph_edge (tenant_id, source_id, type, target_id) VALUES (?, ?, ?, ?)
                ON CONFLICT (tenant_id, source_id, type, target_id) DO UPDATE SET type = EXCLUDED.type
                RETURNING id""")
                .params(tenantId, sourceId, relation.name(), targetId).query(UUID.class).single();
    }

    public void evidence(UUID tenantId, UUID edgeId, UUID documentId, Integer passage, EvidenceKind kind, String snippet,
            double weight, Instant observedAt, String extractorVersion) {
        jdbc.sql("""
                INSERT INTO graph_evidence (tenant_id, edge_id, document_id, passage, kind, snippet, weight, observed_at,
                    extractor_version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(tenantId, edgeId, documentId, passage, kind.code(), snippet, weight,
                        observedAt == null ? null : Timestamp.from(observedAt), extractorVersion)
                .update();
    }

    public void forgetDocument(UUID tenantId, UUID documentId) {
        jdbc.sql("DELETE FROM graph_evidence WHERE tenant_id = ? AND document_id = ?").params(tenantId, documentId).update();
    }

    public void forgetDirectory(UUID tenantId) {
        jdbc.sql("DELETE FROM graph_evidence WHERE tenant_id = ? AND kind = 'directory'").param(tenantId).update();
    }

    /** Relationships no evidence supports any more go, then non-directory entities nothing refers to. */
    public void collectGarbage(UUID tenantId) {
        jdbc.sql("""
                DELETE FROM graph_edge e WHERE e.tenant_id = ?
                  AND NOT EXISTS (SELECT 1 FROM graph_evidence v WHERE v.edge_id = e.id)""").param(tenantId).update();
        jdbc.sql("""
                DELETE FROM graph_entity n WHERE n.tenant_id = ? AND n.type NOT IN ('PERSON', 'TEAM')
                  AND NOT EXISTS (SELECT 1 FROM graph_edge e WHERE e.source_id = n.id OR e.target_id = n.id)""")
                .param(tenantId).update();
    }

    public void processed(UUID tenantId, UUID documentId, long version, String extractorVersion, int unresolved) {
        jdbc.sql("""
                INSERT INTO graph_document_state (document_id, tenant_id, processed_version, status, extractor_version,
                    attempts, last_error, unresolved, processed_at, next_attempt_at, updated_at)
                VALUES (?, ?, ?, 'processed', ?, 0, NULL, ?, now(), now(), now())
                ON CONFLICT (document_id) DO UPDATE SET processed_version = EXCLUDED.processed_version,
                    status = 'processed', extractor_version = EXCLUDED.extractor_version, attempts = 0, last_error = NULL,
                    unresolved = EXCLUDED.unresolved, processed_at = now(), updated_at = now()""")
                .params(documentId, tenantId, version, extractorVersion, unresolved).update();
    }

    public void deleted(UUID tenantId, UUID documentId, long version, String extractorVersion) {
        jdbc.sql("""
                INSERT INTO graph_document_state (document_id, tenant_id, processed_version, status, extractor_version,
                    processed_at, updated_at)
                VALUES (?, ?, ?, 'deleted', ?, now(), now())
                ON CONFLICT (document_id) DO UPDATE SET processed_version = EXCLUDED.processed_version, status = 'deleted',
                    attempts = 0, last_error = NULL, unresolved = 0, processed_at = now(), updated_at = now()""")
                .params(documentId, tenantId, version, extractorVersion).update();
    }

    /** One more failed attempt; the next one waits for {@code next}. */
    public void failed(UUID tenantId, UUID documentId, long version, String extractorVersion, String error, Instant next) {
        String message = error == null ? null : error.length() > 500 ? error.substring(0, 500) : error;
        jdbc.sql("""
                INSERT INTO graph_document_state (document_id, tenant_id, processed_version, status, extractor_version,
                    attempts, last_error, next_attempt_at, updated_at)
                VALUES (?, ?, ?, 'failed', ?, 1, ?, ?, now())
                ON CONFLICT (document_id) DO UPDATE SET processed_version = EXCLUDED.processed_version, status = 'failed',
                    extractor_version = EXCLUDED.extractor_version, attempts = graph_document_state.attempts + 1,
                    last_error = EXCLUDED.last_error, next_attempt_at = EXCLUDED.next_attempt_at, updated_at = now()""")
                .params(documentId, tenantId, version, extractorVersion, message, Timestamp.from(next)).update();
    }

    public int attempts(UUID documentId) {
        return jdbc.sql("SELECT coalesce(max(attempts), 0) FROM graph_document_state WHERE document_id = ?")
                .param(documentId).query(Integer.class).single();
    }

    /**
     * Rebuilds the tenant's graph from its documents: all document evidence goes, so do the
     * relationships and the non-directory entities nothing supports any more (their names and ids are
     * recreated by the next extraction, so an entity named after a first sighting under an older
     * extractor gets its proper name), and every live document is queued again. People and teams
     * keep their ids. Deleted documents stay forgotten.
     */
    public int reprocess(UUID tenantId) {
        jdbc.sql("DELETE FROM graph_evidence WHERE tenant_id = ? AND document_id IS NOT NULL").param(tenantId).update();
        collectGarbage(tenantId);
        return jdbc.sql("DELETE FROM graph_document_state WHERE tenant_id = ? AND status <> 'deleted'").param(tenantId)
                .update();
    }

    // ---- reads -----------------------------------------------------------------------------

    /** Known projects or services by every key they go by (their name and the aliases they were seen under). */
    public Map<String, String> names(UUID tenantId, EntityType type) {
        var out = new LinkedHashMap<String, String>();
        jdbc.sql("""
                SELECT n.key, n.name, a.alias FROM graph_entity n LEFT JOIN graph_alias a ON a.entity_id = n.id
                WHERE n.tenant_id = ? AND n.type = ?""")
                .params(tenantId, type.name())
                .query(rs -> {
                    out.putIfAbsent(rs.getString(1), rs.getString(2));
                    String alias = rs.getString(3);
                    if (alias != null) {
                        out.putIfAbsent(type == EntityType.PROJECT ? Keys.project(alias) : Keys.of(alias), rs.getString(2));
                    }
                });
        return out;
    }

    public Optional<Entity> find(UUID tenantId, UUID id) {
        return jdbc.sql("SELECT * FROM graph_entity WHERE tenant_id = ? AND id = ?").params(tenantId, id)
                .query(this::entity).optional();
    }

    public Optional<Entity> find(UUID tenantId, EntityType type, String key) {
        return jdbc.sql("SELECT * FROM graph_entity WHERE tenant_id = ? AND type = ? AND key = ?")
                .params(tenantId, type.name(), key).query(this::entity).optional();
    }

    public Map<UUID, Entity> find(UUID tenantId, Collection<UUID> ids) {
        var out = new LinkedHashMap<UUID, Entity>();
        if (ids.isEmpty()) {
            return out;
        }
        jdbc.sql("SELECT * FROM graph_entity WHERE tenant_id = :t AND id IN (:ids)")
                .param("t", tenantId).param("ids", List.copyOf(ids))
                .query(this::entity).list().forEach(e -> out.put(e.id(), e));
        return out;
    }

    /** Entities whose name or an alias contains {@code q}; names starting with it first. */
    public List<Entity> search(UUID tenantId, String q, EntityType type, int limit) {
        String needle = q.strip().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return jdbc.sql("""
                SELECT n.* FROM graph_entity n
                WHERE n.tenant_id = :t AND (CAST(:type AS text) IS NULL OR n.type = CAST(:type AS text))
                  AND (lower(n.name) LIKE :contains ESCAPE '\\'
                       OR EXISTS (SELECT 1 FROM graph_alias a WHERE a.entity_id = n.id AND a.alias LIKE :contains ESCAPE '\\'))
                ORDER BY lower(n.name) LIKE :starts ESCAPE '\\' DESC, length(n.name), n.name
                LIMIT :limit""")
                .param("t", tenantId).param("type", type == null ? null : type.name())
                .param("contains", "%" + needle + "%").param("starts", needle + "%").param("limit", limit)
                .query(this::entity).list();
    }

    /** Relationships pointing at these entities (of the given kinds), with their evidence. */
    public List<Edge> into(UUID tenantId, Collection<UUID> targets, Set<Relation> relations, int maxEvidence) {
        return edges(tenantId, "e.target_id", targets, relations, maxEvidence);
    }

    /** Relationships leaving these entities (of the given kinds), with their evidence. */
    public List<Edge> from(UUID tenantId, Collection<UUID> sources, Set<Relation> relations, int maxEvidence) {
        return edges(tenantId, "e.source_id", sources, relations, maxEvidence);
    }

    private List<Edge> edges(UUID tenantId, String column, Collection<UUID> ids, Set<Relation> relations, int maxEvidence) {
        if (ids.isEmpty() || relations.isEmpty()) {
            return List.of();
        }
        var rows = jdbc.sql("""
                SELECT e.id, e.source_id, e.type, e.target_id, v.document_id, v.passage, v.kind, v.snippet, v.weight,
                       v.observed_at
                FROM graph_edge e JOIN graph_evidence v ON v.edge_id = e.id
                WHERE e.tenant_id = :t AND %s IN (:ids) AND e.type IN (:types)
                ORDER BY v.weight DESC, v.observed_at DESC NULLS LAST
                LIMIT :limit""".formatted(column))
                .param("t", tenantId).param("ids", List.copyOf(ids))
                .param("types", relations.stream().map(Enum::name).toList()).param("limit", maxEvidence)
                .query(GraphRepository::row);
        return group(rows.list());
    }

    /** Relationships of people with direct evidence in these documents (anything but a mention). */
    public List<Edge> peopleIn(UUID tenantId, Collection<UUID> documentIds, int maxEvidence) {
        if (documentIds.isEmpty()) {
            return List.of();
        }
        var rows = jdbc.sql("""
                SELECT e.id, e.source_id, e.type, e.target_id, v.document_id, v.passage, v.kind, v.snippet, v.weight,
                       v.observed_at
                FROM graph_evidence v JOIN graph_edge e ON e.id = v.edge_id
                JOIN graph_entity s ON s.id = e.source_id AND s.type = 'PERSON'
                WHERE v.tenant_id = :t AND v.document_id IN (:docs) AND v.kind <> 'mentioned'
                ORDER BY v.weight DESC LIMIT :limit""")
                .param("t", tenantId).param("docs", List.copyOf(documentIds)).param("limit", maxEvidence)
                .query(GraphRepository::row);
        return group(rows.list());
    }

    /** Entities of these types with evidence in these documents (what a document is about), strongest first. */
    public List<Entity> subjectsOf(UUID tenantId, Collection<UUID> documentIds, Set<EntityType> types, int limit) {
        if (documentIds.isEmpty() || types.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("""
                SELECT n.* FROM graph_entity n JOIN (
                    SELECT x.id, max(v.weight) AS weight
                    FROM graph_evidence v JOIN graph_edge e ON e.id = v.edge_id
                    JOIN graph_entity x ON x.id IN (e.source_id, e.target_id)
                    WHERE v.tenant_id = :t AND v.document_id IN (:docs) AND x.type IN (:types)
                    GROUP BY x.id) s ON s.id = n.id
                WHERE n.tenant_id = :t ORDER BY s.weight DESC, n.name LIMIT :limit""")
                .param("t", tenantId).param("docs", List.copyOf(documentIds))
                .param("types", types.stream().map(Enum::name).toList()).param("limit", limit)
                .query(this::entity).list();
    }

    /**
     * Incidents the text names: by the words of their label or any title they were seen under ("the
     * checkout incident" finds "Checkout outage (2025-12-05)" through "Checkout API outage — RCA").
     * A question that talks about an incident needs one distinctive shared word; otherwise two.
     */
    public List<Entity> incidentsNamed(UUID tenantId, String text, int limit) {
        var words = new java.util.LinkedHashSet<String>();
        for (String w : Keys.of(text).split(" ")) {
            if (w.length() >= 4 && !STOP.contains(w)) {
                words.add(w);
            }
        }
        if (words.isEmpty()) {
            return List.of();
        }
        boolean aboutIncidents = INCIDENT_WORDS.matcher(text).find();
        var names = new LinkedHashMap<UUID, Set<String>>();
        var entities = new LinkedHashMap<UUID, Entity>();
        jdbc.sql("""
                SELECT n.*, a.alias FROM graph_entity n LEFT JOIN graph_alias a ON a.entity_id = n.id
                WHERE n.tenant_id = ? AND n.type = 'INCIDENT'""").param(tenantId)
                .query(rs -> {
                    var e = entity(rs, 0);
                    entities.putIfAbsent(e.id(), e);
                    var set = names.computeIfAbsent(e.id(), k -> new java.util.HashSet<>(List.of(e.key().split(" "))));
                    String alias = rs.getString("alias");
                    if (alias != null) {
                        set.addAll(List.of(Keys.of(alias).split(" ")));
                    }
                });
        var matches = new LinkedHashMap<Entity, Long>();
        for (var e : entities.values()) {
            var name = names.get(e.id());
            long shared = words.stream().filter(w -> name.contains(w) && !STOP.contains(w)).count();
            boolean distinctive = words.stream().anyMatch(w -> w.length() >= 5 && name.contains(w));
            if (shared >= 2 || (aboutIncidents && shared >= 1 && distinctive)) {
                matches.put(e, shared);
            }
        }
        // the incident sharing most words with the question first
        return matches.entrySet().stream().sorted(Map.Entry.<Entity, Long>comparingByValue().reversed()).limit(limit)
                .map(Map.Entry::getKey).toList();
    }

    private static final java.util.regex.Pattern INCIDENT_WORDS = java.util.regex.Pattern.compile(
            "(?i)\\b(incident|outage|rca|post-?mortem|root cause)\\b");
    private static final Set<String> STOP = Set.of("incident", "outage", "postmortem", "mortem", "worked", "working", "people",
            "person", "find", "summarize", "summarise", "what", "happened", "which", "about", "with", "that", "this", "from",
            "have", "were", "know", "knows", "help", "during", "after", "before", "team", "who", "the", "and", "service",
            "project", "errors", "issue", "issues");

    /** Documents behind any relationship of these entities, strongest first (to decide who may see them). */
    public Map<UUID, List<UUID>> documentsOf(UUID tenantId, Collection<UUID> entityIds, int perEntity) {
        var out = new LinkedHashMap<UUID, List<UUID>>();
        if (entityIds.isEmpty()) {
            return out;
        }
        jdbc.sql("""
                SELECT entity_id, document_id FROM (
                    SELECT n.id AS entity_id, v.document_id,
                           row_number() OVER (PARTITION BY n.id ORDER BY max(v.weight) DESC) AS rank
                    FROM unnest(CAST(:ids AS uuid[])) AS n(id)
                    JOIN graph_edge e ON e.source_id = n.id OR e.target_id = n.id
                    JOIN graph_evidence v ON v.edge_id = e.id AND v.document_id IS NOT NULL
                    WHERE e.tenant_id = :t
                    GROUP BY n.id, v.document_id) x
                WHERE rank <= :per""")
                .param("t", tenantId).param("ids", entityIds.toArray(UUID[]::new)).param("per", perEntity)
                .query(rs -> {
                    out.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>()).add(rs.getObject(2, UUID.class));
                });
        return out;
    }

    public record Status(Map<String, Long> entities, long relationships, long evidence, Map<String, Long> documents,
            Instant lastProcessedAt, long unresolvedMentions, List<Failure> failures) {
    }

    public record Failure(UUID documentId, String error, Instant updatedAt) {
    }

    public Status status(UUID tenantId) {
        var entities = new TreeMap<String, Long>();
        jdbc.sql("SELECT type, count(*) FROM graph_entity WHERE tenant_id = ? GROUP BY type").param(tenantId)
                .query(rs -> {
                    entities.put(rs.getString(1), rs.getLong(2));
                });
        var documents = new TreeMap<String, Long>(Map.of("processed", 0L, "failed", 0L));
        jdbc.sql("SELECT status, count(*) FROM graph_document_state WHERE tenant_id = ? GROUP BY status").param(tenantId)
                .query(rs -> {
                    documents.put(rs.getString(1), rs.getLong(2));
                });
        long edges = jdbc.sql("SELECT count(*) FROM graph_edge WHERE tenant_id = ?").param(tenantId).query(Long.class).single();
        long evidence = jdbc.sql("SELECT count(*) FROM graph_evidence WHERE tenant_id = ?").param(tenantId)
                .query(Long.class).single();
        var last = jdbc.sql("""
                SELECT max(processed_at), coalesce(sum(unresolved), 0) FROM graph_document_state
                WHERE tenant_id = ? AND status = 'processed'""").param(tenantId)
                .query((rs, n) -> new Object[] {rs.getTimestamp(1), rs.getLong(2)}).single();
        var failures = jdbc.sql("""
                SELECT document_id, last_error, updated_at FROM graph_document_state
                WHERE tenant_id = ? AND status = 'failed' ORDER BY updated_at DESC LIMIT 20""").param(tenantId)
                .query((rs, n) -> new Failure(rs.getObject(1, UUID.class), rs.getString(2), rs.getTimestamp(3).toInstant()))
                .list();
        Timestamp at = (Timestamp) last[0];
        return new Status(entities, edges, evidence, documents, at == null ? null : at.toInstant(), (Long) last[1], failures);
    }

    // ---- mapping ---------------------------------------------------------------------------

    private Entity entity(ResultSet rs, int n) throws SQLException {
        return new Entity(rs.getObject("id", UUID.class), EntityType.valueOf(rs.getString("type")), rs.getString("name"),
                rs.getString("key"), rs.getObject("app_user_id", UUID.class),
                json.readValue(rs.getString("attributes"), new TypeReference<Map<String, Object>>() { }));
    }

    private record Row(UUID edgeId, UUID sourceId, Relation relation, UUID targetId, Evidence evidence) {
    }

    private static Row row(ResultSet rs, int n) throws SQLException {
        Timestamp observed = rs.getTimestamp(10);
        return new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), Relation.valueOf(rs.getString(3)),
                rs.getObject(4, UUID.class), new Evidence(rs.getObject(5, UUID.class), rs.getObject(6, Integer.class),
                EvidenceKind.of(rs.getString(7)), rs.getString(8), rs.getDouble(9),
                observed == null ? null : observed.toInstant()));
    }

    // one Edge per relationship, its evidence in the order the rows came (strongest first)
    private static List<Edge> group(List<Row> rows) {
        var edges = new LinkedHashMap<UUID, Edge>();
        for (var r : rows) {
            edges.computeIfAbsent(r.edgeId(), id -> new Edge(id, r.sourceId(), r.relation(), r.targetId(), new ArrayList<>()))
                    .evidence().add(r.evidence());
        }
        return List.copyOf(edges.values());
    }
}
