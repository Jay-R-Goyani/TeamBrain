package com.teambrain.graph;

import com.teambrain.documents.DocumentAccess;
import com.teambrain.documents.DocumentSearch;
import com.teambrain.graph.internal.GraphRepository.Edge;
import com.teambrain.graph.internal.GraphRepository.Entity;
import com.teambrain.graph.internal.GraphRepository;
import com.teambrain.graph.internal.Mentions;
import com.teambrain.identity.Users;
import com.teambrain.permissions.UserRef;
import com.teambrain.search.SearchService.PassageAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Reads of the graph for one user. Traversal is bounded (one hop from the entity asked about, two
 * for related projects) and everything returned is backed by evidence the user can read right now;
 * an entity known only from documents they can't read doesn't exist for them.
 */
@Service
public class KnowledgeGraph {

    private static final int EDGE_ROWS = 2000;
    private static final int EVIDENCE_SHOWN = 5;

    private final GraphRepository graph;
    private final DocumentSearch search;
    private final DocumentAccess access;
    private final Users users;
    private final GraphProperties props;

    KnowledgeGraph(GraphRepository graph, DocumentSearch search, DocumentAccess access, Users users, GraphProperties props) {
        this.graph = graph;
        this.search = search;
        this.access = access;
        this.users = users;
        this.props = props;
    }

    public record EntityRef(UUID id, EntityType type, String name, String detail) {
    }

    public record EvidenceView(EvidenceKind kind, UUID documentId, String title, String source, String docType,
            String snippet, Integer passage, Instant updatedAt) {
    }

    public record RelationshipView(Relation type, String direction, EntityRef other, Strength strength, int evidenceCount,
            List<EvidenceView> evidence) {
    }

    public record EntityView(UUID id, EntityType type, String name, String detail, List<RelationshipView> relationships) {
    }

    public record RelatedEntity(EntityRef entity, List<String> reasons, double score) {
    }

    Visibility visibility(UserRef user) {
        return new Visibility(user, search, access, users, props.maxEvidenceDocuments());
    }

    /** Entities whose name matches, that this user can see. */
    public List<EntityRef> search(UserRef user, String q, EntityType type, int limit) {
        var vis = visibility(user);
        var candidates = graph.search(user.tenantId(), q, type, limit * 4);
        var visible = visible(vis, candidates);
        return candidates.stream().filter(e -> visible.contains(e.id())).limit(limit).map(KnowledgeGraph::ref).toList();
    }

    /** One entity with its relationships and their evidence; empty if it isn't visible to this user. */
    public Optional<EntityView> entity(UserRef user, UUID id) {
        var entity = graph.find(user.tenantId(), id);
        if (entity.isEmpty()) {
            return Optional.empty();
        }
        var vis = visibility(user);
        var all = EnumSet.allOf(Relation.class);
        var out = graph.from(user.tenantId(), List.of(id), all, EDGE_ROWS);
        var in = graph.into(user.tenantId(), List.of(id), all, EDGE_ROWS);
        var edges = new ArrayList<Edge>(out);
        edges.addAll(in);
        vis.check(Visibility.documents(edges));
        var others = new HashSet<UUID>();
        edges.forEach(e -> others.add(e.sourceId().equals(id) ? e.targetId() : e.sourceId()));
        var entities = graph.find(user.tenantId(), others);

        var relationships = new ArrayList<RelationshipView>();
        for (var e : edges) {
            var evidence = e.evidence().stream().filter(v -> vis.visible(v.documentId(), v.kind())).toList();
            boolean outgoing = e.sourceId().equals(id);
            var other = entities.get(outgoing ? e.targetId() : e.sourceId());
            if (evidence.isEmpty() || other == null || !shown(vis, other)) {
                continue;
            }
            relationships.add(new RelationshipView(e.relation(), outgoing ? "out" : "in", ref(other),
                    Strength.of(evidence, props), (int) evidence.stream().map(GraphRepository.Evidence::documentId).distinct()
                            .count(), evidence.stream().limit(EVIDENCE_SHOWN).map(v -> view(vis, v)).toList()));
        }
        var e = entity.get();
        boolean visible = e.type().fromDirectory() ? shown(vis, e) : !relationships.isEmpty();
        if (!visible) {
            return Optional.empty();
        }
        relationships.sort(Comparator.comparing(RelationshipView::strength).thenComparing(r -> -r.evidenceCount()));
        return Optional.of(new EntityView(e.id(), e.type(), e.name(), detail(e),
                List.copyOf(relationships.subList(0, Math.min(60, relationships.size())))));
    }

    /**
     * Projects (and services) related to this one through what they share: technologies, people,
     * owning teams, topics. Each reason comes from evidence the user can read on both sides.
     */
    public List<RelatedEntity> related(UserRef user, UUID id) {
        var entity = graph.find(user.tenantId(), id);
        if (entity.isEmpty() || !(entity.get().type() == EntityType.PROJECT || entity.get().type() == EntityType.SERVICE)) {
            return List.of();
        }
        UUID tenant = user.tenantId();
        var vis = visibility(user);
        var mine = new ArrayList<Edge>(graph.from(tenant, List.of(id), EnumSet.of(Relation.USES, Relation.OWNED_BY,
                Relation.INVOLVES), EDGE_ROWS));
        mine.addAll(graph.into(tenant, List.of(id), EnumSet.of(Relation.WORKED_ON, Relation.OWNS), EDGE_ROWS));
        vis.check(Visibility.documents(mine));
        mine.removeIf(e -> e.evidence().stream().noneMatch(v -> vis.readable(v.documentId())));
        if (mine.isEmpty()) {
            return List.of();
        }
        var shared = new LinkedHashMap<UUID, Relation>();
        mine.forEach(e -> shared.put(e.sourceId().equals(id) ? e.targetId() : e.sourceId(), e.relation()));

        // the other side: who else uses, is owned by, involves... or is worked on by the same people
        var theirs = new ArrayList<Edge>();
        theirs.addAll(graph.into(tenant, keys(shared, Relation.USES), EnumSet.of(Relation.USES), EDGE_ROWS));
        theirs.addAll(graph.into(tenant, keys(shared, Relation.OWNED_BY), EnumSet.of(Relation.OWNED_BY), EDGE_ROWS));
        theirs.addAll(graph.into(tenant, keys(shared, Relation.INVOLVES), EnumSet.of(Relation.INVOLVES), EDGE_ROWS));
        var people = new HashSet<UUID>(keys(shared, Relation.WORKED_ON));
        people.addAll(keys(shared, Relation.OWNS));
        theirs.addAll(graph.from(tenant, people, EnumSet.of(Relation.WORKED_ON, Relation.OWNS), EDGE_ROWS));
        theirs.removeIf(e -> e.sourceId().equals(id) || e.targetId().equals(id));
        vis.check(Visibility.documents(theirs));

        var names = graph.find(tenant, shared.keySet());
        var byOther = new LinkedHashMap<UUID, Map<Relation, Set<String>>>();
        for (var e : theirs) {
            if (e.evidence().stream().noneMatch(v -> vis.readable(v.documentId()))) {
                continue;
            }
            boolean viaPerson = e.relation() == Relation.WORKED_ON || e.relation() == Relation.OWNS;
            UUID other = viaPerson ? e.targetId() : e.sourceId();
            UUID common = viaPerson ? e.sourceId() : e.targetId();
            var name = names.get(common);
            if (name != null && (!viaPerson || vis.activePerson(name.appUserId()))) {
                byOther.computeIfAbsent(other, k -> new LinkedHashMap<>())
                        .computeIfAbsent(viaPerson ? Relation.WORKED_ON : e.relation(), k -> new TreeSet<>()).add(name.name());
            }
        }
        var others = graph.find(tenant, byOther.keySet());
        var out = new ArrayList<RelatedEntity>();
        byOther.forEach((other, why) -> {
            var e = others.get(other);
            if (e == null || !(e.type() == EntityType.PROJECT || e.type() == EntityType.SERVICE)) {
                return;
            }
            double score = 0;
            var reasons = new ArrayList<String>();
            for (var w : why.entrySet()) {
                var list = List.copyOf(w.getValue());
                switch (w.getKey()) {
                    case USES -> {
                        score += 2.0 * list.size();
                        reasons.add("Both use " + join(list));
                    }
                    case WORKED_ON -> {
                        score += 1.5 * list.size();
                        reasons.add(join(list) + (list.size() == 1 ? " works" : " work") + " on both");
                    }
                    case OWNED_BY -> {
                        score += 1.0 * list.size();
                        reasons.add("Both owned by " + join(list));
                    }
                    case INVOLVES -> {
                        score += 0.5 * list.size();
                        reasons.add("Both involve " + join(list).toLowerCase(Locale.ROOT));
                    }
                    default -> {
                    }
                }
            }
            out.add(new RelatedEntity(ref(e), reasons, Math.round(score * 10) / 10.0));
        });
        out.sort(Comparator.comparingDouble(RelatedEntity::score).reversed());
        return List.copyOf(out.subList(0, Math.min(props.maxResults(), out.size())));
    }

    /**
     * Passages that tell what the graph knows about the entities a question names (and, for "similar
     * projects" questions, about related ones): extra evidence for answers, readable ones only.
     */
    public List<PassageAddress> contextFor(UserRef user, String question, int max) {
        UUID tenant = user.tenantId();
        var named = Mentions.in(question, graph.names(tenant, EntityType.PROJECT), graph.names(tenant, EntityType.SERVICE));
        var ids = new ArrayList<UUID>();
        for (var n : named) {
            graph.find(tenant, n.type(), n.key()).ifPresent(e -> ids.add(e.id()));
        }
        ids.addAll(teamWork(tenant, question));
        if (ids.isEmpty()) {
            return List.of();
        }
        var vis = visibility(user);
        var focus = new ArrayList<>(ids);
        if (Mentions.asksForRelated(question)) {
            for (UUID id : ids) {
                related(user, id).stream().limit(3).forEach(r -> focus.add(r.entity().id()));
            }
        }
        var about = EnumSet.of(Relation.USES, Relation.OWNED_BY, Relation.INVOLVES, Relation.OWNS, Relation.WORKED_ON,
                Relation.AFFECTS, Relation.RESOLVED);
        var edges = new ArrayList<Edge>(graph.from(tenant, focus, about, EDGE_ROWS));
        edges.addAll(graph.into(tenant, focus, about, EDGE_ROWS));
        edges.sort(Comparator.comparingDouble(e -> -e.evidence().getFirst().weight()));
        vis.check(Visibility.documents(edges));
        var out = new LinkedHashSet<PassageAddress>();
        // a few passages per entity, so one busy project doesn't crowd out the others
        var perEntity = new LinkedHashMap<UUID, Integer>();
        for (var e : edges) {
            UUID owner = focus.contains(e.sourceId()) ? e.sourceId() : e.targetId();
            for (var v : e.evidence()) {
                if (out.size() >= max) {
                    return List.copyOf(out);
                }
                if (v.passage() != null && vis.readable(v.documentId()) && perEntity.getOrDefault(owner, 0) < 3
                        && out.add(new PassageAddress(v.documentId(), v.passage()))) {
                    perEntity.merge(owner, 1, Integer::sum);
                }
            }
        }
        return List.copyOf(out);
    }

    /**
     * "What is the platform team working on?": the projects and services the team owns, or its people
     * own or work on, strongest evidence first.
     */
    private List<UUID> teamWork(UUID tenant, String question) {
        var teams = new ArrayList<UUID>();
        for (String key : Mentions.teams(question, graph.names(tenant, EntityType.TEAM))) {
            graph.find(tenant, EntityType.TEAM, key).ifPresent(t -> teams.add(t.id()));
        }
        if (teams.isEmpty()) {
            return List.of();
        }
        var people = graph.into(tenant, teams, EnumSet.of(Relation.MEMBER_OF), EDGE_ROWS).stream().map(Edge::sourceId).distinct().toList();
        var work = new ArrayList<Edge>(graph.from(tenant, people, EnumSet.of(Relation.OWNS, Relation.WORKED_ON), EDGE_ROWS));
        work.addAll(graph.into(tenant, teams, EnumSet.of(Relation.OWNED_BY), EDGE_ROWS));
        var weight = new HashMap<UUID, Double>();
        for (var e : work) {
            UUID thing = teams.contains(e.targetId()) ? e.sourceId() : e.targetId();
            weight.merge(thing, e.evidence().stream().mapToDouble(GraphRepository.Evidence::weight).sum(), Double::sum);
        }
        var things = graph.find(tenant, weight.keySet());
        return weight.entrySet().stream()
                .filter(w -> things.containsKey(w.getKey())
                        && EnumSet.of(EntityType.PROJECT, EntityType.SERVICE).contains(things.get(w.getKey()).type()))
                .sorted(Map.Entry.<UUID, Double>comparingByValue().reversed())
                .limit(4).map(Map.Entry::getKey).toList();
    }

    public record GraphNode(UUID id, EntityType type, String name, String detail, int depth) {
    }

    public record GraphEdge(UUID source, Relation type, UUID target, Strength strength, int evidenceCount) {
    }

    /** A bounded neighbourhood of one entity; {@code truncated} says the node cap cut it short. */
    public record Neighborhood(GraphNode center, List<GraphNode> nodes, List<GraphEdge> edges, boolean truncated) {
    }

    private static final int MAX_DEPTH = 2;
    private static final int MAX_NODES = 60;

    /**
     * The entity and what connects to it, up to {@code depth} hops (at most {@value #MAX_DEPTH}) and
     * {@code maxNodes} nodes (at most {@value #MAX_NODES}), nearest first. Every edge shown has evidence
     * this user can read; mentions are left out (they're not relationships). Empty when the centre
     * isn't visible.
     */
    public Optional<Neighborhood> explore(UserRef user, UUID id, int depth, int maxNodes) {
        var entity = graph.find(user.tenantId(), id);
        if (entity.isEmpty()) {
            return Optional.empty();
        }
        int hops = Math.max(1, Math.min(depth, MAX_DEPTH));
        int cap = Math.max(5, Math.min(maxNodes, MAX_NODES));
        var vis = visibility(user);
        var relations = EnumSet.complementOf(EnumSet.of(Relation.MENTIONED));
        var nodes = new LinkedHashMap<UUID, GraphNode>();
        var edges = new LinkedHashMap<UUID, GraphEdge>();
        var seen = new HashSet<UUID>();
        var frontier = List.of(id);
        boolean truncated = false;
        for (int hop = 1; hop <= hops && !frontier.isEmpty() && !truncated; hop++) {
            seen.addAll(frontier);
            var found = new ArrayList<Edge>(graph.from(user.tenantId(), frontier, relations, EDGE_ROWS));
            found.addAll(graph.into(user.tenantId(), frontier, relations, EDGE_ROWS));
            vis.check(Visibility.documents(found));
            var others = new LinkedHashSet<UUID>();
            found.forEach(e -> {
                others.add(e.sourceId());
                others.add(e.targetId());
            });
            var entities = graph.find(user.tenantId(), others);
            var next = new ArrayList<UUID>();
            // strongest relationships first, so the cap keeps the ones that matter
            found.sort(Comparator.comparingDouble(e -> -e.evidence().stream().mapToDouble(GraphRepository.Evidence::weight).sum()));
            for (var e : found) {
                if (edges.containsKey(e.id())) {
                    continue;
                }
                var evidence = e.evidence().stream().filter(v -> vis.visible(v.documentId(), v.kind())).toList();
                var source = entities.get(e.sourceId());
                var target = entities.get(e.targetId());
                if (evidence.isEmpty() || source == null || target == null || !shown(vis, source) || !shown(vis, target)) {
                    continue;
                }
                UUID other = seen.contains(e.sourceId()) ? e.targetId() : e.sourceId();
                if (!nodes.containsKey(other) && !other.equals(id)) {
                    if (nodes.size() + 1 >= cap) {
                        truncated = true;
                        break;
                    }
                    nodes.put(other, node(entities.get(other), hop));
                    next.add(other);
                }
                edges.put(e.id(), new GraphEdge(e.sourceId(), e.relation(), e.targetId(), Strength.of(evidence, props),
                        (int) evidence.stream().map(GraphRepository.Evidence::documentId).distinct().count()));
            }
            frontier = next.stream().filter(n -> !seen.contains(n)).toList();
        }
        var centre = entity.get();
        boolean visible = centre.type().fromDirectory() ? shown(vis, centre) : !edges.isEmpty();
        if (!visible) {
            return Optional.empty();
        }
        return Optional.of(new Neighborhood(node(centre, 0), List.copyOf(nodes.values()), List.copyOf(edges.values()), truncated));
    }

    /** Entities of these types that this user can see and that these documents are evidence for. */
    public List<EntityRef> entitiesIn(UserRef user, Collection<UUID> documentIds, Set<EntityType> types, int limit) {
        var candidates = graph.subjectsOf(user.tenantId(), documentIds, types, limit * 4);
        var vis = visibility(user);
        var visible = visible(vis, candidates);
        return candidates.stream().filter(e -> visible.contains(e.id())).limit(limit).map(KnowledgeGraph::ref).toList();
    }

    private static GraphNode node(Entity e, int depth) {
        return new GraphNode(e.id(), e.type(), e.name(), detail(e), depth);
    }

    // ---- helpers ---------------------------------------------------------------------------

    /** Ids of these entities the user may see: directory ones while active, others with readable evidence. */
    Set<UUID> visible(Visibility vis, List<Entity> entities) {
        var out = new HashSet<UUID>();
        var others = new ArrayList<UUID>();
        for (var e : entities) {
            if (e.type().fromDirectory()) {
                if (shown(vis, e)) {
                    out.add(e.id());
                }
            } else {
                others.add(e.id());
            }
        }
        var docs = graph.documentsOf(vis.user().tenantId(), others, 5);
        vis.check(docs.values().stream().flatMap(List::stream).toList());
        docs.forEach((entity, ids) -> {
            if (ids.stream().anyMatch(vis::readable)) {
                out.add(entity);
            }
        });
        return out;
    }

    private static boolean shown(Visibility vis, Entity e) {
        return e.type() != EntityType.PERSON || vis.activePerson(e.appUserId());
    }

    static EntityRef ref(Entity e) {
        return new EntityRef(e.id(), e.type(), e.name(), detail(e));
    }

    static String detail(Entity e) {
        if (e.type() != EntityType.PERSON) {
            return null;
        }
        Object title = e.attributes().get("title");
        Object team = e.attributes().get("team");
        if (title == null && team == null) {
            return null;
        }
        return title == null ? team.toString() : team == null ? title.toString() : title + " · " + team;
    }

    static EvidenceView view(Visibility vis, GraphRepository.Evidence v) {
        var info = v.documentId() == null ? null : vis.info(v.documentId());
        return new EvidenceView(v.kind(), v.documentId(), info == null ? null : info.title(), info == null ? null : info.source(),
                info == null ? null : info.docType(), v.snippet(), v.passage(), info == null ? null : info.updatedAt());
    }

    private static List<UUID> keys(Map<UUID, Relation> shared, Relation relation) {
        return shared.entrySet().stream().filter(e -> e.getValue() == relation).map(Map.Entry::getKey).toList();
    }

    static String join(List<String> items) {
        if (items.size() <= 1) {
            return items.isEmpty() ? "" : items.getFirst();
        }
        return String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.getLast();
    }
}
