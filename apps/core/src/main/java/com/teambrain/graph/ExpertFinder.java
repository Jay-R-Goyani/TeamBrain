package com.teambrain.graph;

import com.teambrain.documents.SearchFilters;
import com.teambrain.graph.KnowledgeGraph.EntityRef;
import com.teambrain.graph.internal.GraphRepository.Edge;
import com.teambrain.graph.internal.GraphRepository.Entity;
import com.teambrain.graph.internal.GraphRepository;
import com.teambrain.graph.internal.Mentions;
import com.teambrain.permissions.UserRef;
import com.teambrain.search.SearchService.SearchRequest;
import com.teambrain.search.SearchService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Who has demonstrated experience with a topic, ranked by evidence the asker can read. The score is
 * a documented heuristic (weights in {@link GraphProperties}): direct work (owning, being assigned,
 * writing) counts most, taking part in discussions less, being mentioned not at all; evidence
 * fades with age, each document's contribution is capped and a few independent documents earn a
 * small bonus. When nothing reaches "good evidence" the result says so instead of naming someone.
 */
@Service
public class ExpertFinder {

    public static final String NOT_ENOUGH = "We couldn't find enough evidence to confidently identify an expert.";

    private static final Pattern NAMED_PROJECT = Pattern.compile("\\b[Pp]roject\\s+\\p{Lu}");
    // "Who owns Project Atlas?": the owner answers it, however many documents a contributor wrote
    // the role an "Owners" list gives the person who owns the whole thing, as opposed to a part of it
    // ("Event pipeline owner"), a counterpart ("Product") or an incident ("Incident lead")
    private static final Pattern PRIMARY_OWNER = Pattern.compile("(?i)^\\W*(owner|project owner|service owner|owned by|"
            + "engineering manager|manager|project lead|tech lead|technical lead|team lead|lead|dri|accountable)\\s*:");
    private static final Pattern QUALIFIED_ROLE = Pattern.compile("(?i)^\\W*([\\p{L} ]+?)\\s+(owner|lead)\\s*:");
    private static final Pattern OWNERSHIP = Pattern.compile("(?i)\\b(who owns|owner of|owners of|owned by|which team owns|"
            + "what team owns|who is responsible for|who maintains|who leads)\\b");
    private static final Set<Relation> EXPERIENCE = EnumSet.of(Relation.WORKED_ON, Relation.OWNS, Relation.WORKED_WITH,
            Relation.DISCUSSED, Relation.RESOLVED);
    private static final int ROWS = 5000;
    private static final int REASONS = 4;

    private final GraphRepository graph;
    private final KnowledgeGraph knowledge;
    private final SearchService search;
    private final GraphProperties props;
    private final Clock clock;

    ExpertFinder(GraphRepository graph, KnowledgeGraph knowledge, SearchService search, GraphProperties props, Clock clock) {
        this.graph = graph;
        this.knowledge = knowledge;
        this.search = search;
        this.props = props;
        this.clock = clock;
    }

    public record Reason(String text, EvidenceKind kind, UUID documentId, String title, String source, String docType,
            Integer passage, Instant updatedAt) {
    }

    public record Expert(UUID personId, String name, String title, String team, String email, Strength strength,
            double score, List<Reason> reasons, List<EntityRef> related) {
    }

    public record Result(String query, List<EntityRef> topics, List<Expert> experts, boolean insufficient, String message) {
    }

    public Result find(UserRef user, String query, int limit) {
        int n = Math.max(1, Math.min(limit, props.maxResults()));
        UUID tenant = user.tenantId();
        var vis = knowledge.visibility(user);

        // what the question is about: named technologies, topics, projects, services the user can see
        var candidates = new ArrayList<Entity>();
        for (var named : Mentions.in(query, graph.names(tenant, EntityType.PROJECT), graph.names(tenant, EntityType.SERVICE))) {
            graph.find(tenant, named.type(), named.key()).ifPresent(candidates::add);
        }
        // "who worked on the checkout incident?": incidents whose words the question repeats
        // (all matches first, then visibility, then the limit: hidden incidents mustn't crowd out visible ones)
        candidates.addAll(graph.incidentsNamed(tenant, query, 50));
        var visible = knowledge.visible(vis, candidates);
        int[] incidents = {0};
        var named = candidates.stream().filter(e -> visible.contains(e.id()))
                .filter(e -> e.type() != EntityType.INCIDENT || incidents[0]++ < 3).toList();
        // the most specific thing asked about wins: "Who owns the Checkout API?" is about the service,
        // not the broad Payments topic its words also match
        boolean specific = named.stream().anyMatch(e -> e.type() != EntityType.TOPIC);
        var topics = named.stream().filter(e -> !specific || e.type() != EntityType.TOPIC).toList();

        var scores = new LinkedHashMap<UUID, Person>();
        var owners = new java.util.HashSet<UUID>();
        boolean aboutOwnership = OWNERSHIP.matcher(query).find();
        if (!topics.isEmpty()) {
            var ids = topics.stream().map(Entity::id).toList();
            var direct = graph.into(tenant, ids, EXPERIENCE, ROWS);
            vis.check(Visibility.documents(direct));
            var names = names(topics);
            for (var e : direct) {
                add(scores, e, names.get(e.targetId()), null, vis);
                if (aboutOwnership && e.relation() == Relation.OWNS && e.evidence().stream()
                        .anyMatch(v -> v.kind() != EvidenceKind.MENTIONED && vis.readable(v.documentId())
                                && primaryOwner(v.snippet(), topics.stream().filter(t -> t.id().equals(e.targetId()))
                                        .findFirst().orElse(null)))) {
                    owners.add(e.sourceId());
                }
            }
            indirect(tenant, topics, vis, scores);
        } else if (!NAMED_PROJECT.matcher(query).find()) {
            // no known topic in the question: people behind the documents that match its words (semantic-only
            // matches are too loose to name a person on). A question naming a project the user can't see gets
            // no one, whether or not that project exists, so the answer can't tell a hidden project from none.
            var docs = search.search(user, new SearchRequest(query, SearchFilters.none(), 0, 8)).results().stream()
                    .filter(r -> !"semantic".equals(r.matchedBy())).map(SearchService.Result::documentId).distinct().toList();
            var edges = graph.peopleIn(tenant, docs, ROWS);
            vis.check(docs);
            var targets = graph.find(tenant, edges.stream().map(Edge::targetId).toList());
            for (var e : edges) {
                var target = targets.get(e.targetId());
                add(scores, e, target == null ? null : target.name(), null, vis);
            }
        }

        var people = graph.find(tenant, scores.keySet());
        var experts = new ArrayList<Expert>();
        scores.forEach((id, p) -> {
            var person = people.get(id);
            if (person == null || person.type() != EntityType.PERSON || !vis.activePerson(person.appUserId())) {
                return;
            }
            var e = p.expert(person, vis);
            if (e != null) {
                experts.add(e);
            }
        });
        // owners of what was asked about first when the question is about ownership, then by score
        experts.sort(Comparator.comparing((Expert x) -> !owners.contains(x.personId()))
                .thenComparing(Comparator.comparingDouble(Expert::score).reversed()));
        var top = new ArrayList<>(experts.subList(0, Math.min(n, experts.size())));
        withRelated(tenant, top, topics, vis);
        boolean insufficient = top.stream().allMatch(e -> e.strength() == Strength.LIMITED);
        return new Result(query, topics.stream().map(KnowledgeGraph::ref).toList(), List.copyOf(top), insufficient,
                insufficient ? NOT_ENOUGH : null);
    }

    // "Engineering manager: X", "Owner: X", or "<the thing's own name> owner/lead: X" ("Payments lead"
    // for Payment Modernization, "Workflow owner" for the Workflow Engine)
    static boolean primaryOwner(String snippet, Entity entity) {
        if (snippet == null || entity == null) {
            return false;
        }
        var primary = PRIMARY_OWNER.matcher(snippet);
        if (primary.find()) {
            // a service overview's "Service owner" owns the service, not the project it belongs to
            return !primary.group(1).equalsIgnoreCase("service owner") || entity.type() == EntityType.SERVICE;
        }
        var m = QUALIFIED_ROLE.matcher(snippet);
        String entityName = entity.name();
        if (!m.find() || entityName == null) {
            return false;
        }
        var name = new java.util.HashSet<String>();
        for (String w : entityName.toLowerCase(java.util.Locale.ROOT).split("\\W+")) {
            name.add(w.endsWith("s") ? w.substring(0, w.length() - 1) : w);
        }
        name.remove("project");
        for (String w : m.group(1).toLowerCase(java.util.Locale.ROOT).split("\\s+")) {
            if (w.length() > 2 && name.contains(w.endsWith("s") ? w.substring(0, w.length() - 1) : w)) {
                return true;
            }
        }
        return false;
    }

    // people who worked on a project that uses the technology asked about count a little towards it
    private void indirect(UUID tenant, List<Entity> topics, Visibility vis, Map<UUID, Person> scores) {
        var techs = topics.stream().filter(t -> t.type() == EntityType.TECHNOLOGY).map(Entity::id).toList();
        if (techs.isEmpty()) {
            return;
        }
        var uses = graph.into(tenant, techs, EnumSet.of(Relation.USES), ROWS);
        vis.check(Visibility.documents(uses));
        var projects = new LinkedHashMap<UUID, UUID>();
        uses.stream().filter(e -> e.evidence().stream().anyMatch(v -> vis.readable(v.documentId())))
                .forEach(e -> projects.putIfAbsent(e.sourceId(), e.targetId()));
        if (projects.isEmpty()) {
            return;
        }
        var work = graph.into(tenant, projects.keySet(), EnumSet.of(Relation.WORKED_ON, Relation.OWNS), ROWS);
        vis.check(Visibility.documents(work));
        var ids = new LinkedHashSet<>(projects.keySet());
        ids.addAll(projects.values());
        var names = graph.find(tenant, ids);
        for (var e : work) {
            var project = names.get(e.targetId());
            var tech = names.get(projects.get(e.targetId()));
            if (project != null && tech != null) {
                add(scores, e, tech.name(), project.name(), vis);
            }
        }
    }

    private void add(Map<UUID, Person> scores, Edge e, String topic, String viaProject, Visibility vis) {
        for (var v : e.evidence()) {
            if (v.kind() == EvidenceKind.MENTIONED || !vis.readable(v.documentId())) {
                continue;
            }
            scores.computeIfAbsent(e.sourceId(), k -> new Person()).add(v, topic, viaProject);
        }
    }

    private void withRelated(UUID tenant, List<Expert> experts, List<Entity> topics, Visibility vis) {
        if (experts.isEmpty()) {
            return;
        }
        var ids = experts.stream().map(Expert::personId).toList();
        var edges = graph.from(tenant, ids, EnumSet.of(Relation.WORKED_ON, Relation.OWNS, Relation.WORKED_WITH), ROWS);
        vis.check(Visibility.documents(edges));
        var asked = topics.stream().map(Entity::id).toList();
        var weights = new HashMap<UUID, Map<UUID, Double>>();
        for (var e : edges) {
            if (asked.contains(e.targetId())) {
                continue;
            }
            double w = e.evidence().stream().filter(v -> v.kind() != EvidenceKind.MENTIONED && vis.readable(v.documentId()))
                    .mapToDouble(GraphRepository.Evidence::weight).sum();
            if (w > 0) {
                weights.computeIfAbsent(e.sourceId(), k -> new HashMap<>()).merge(e.targetId(), w, Double::sum);
            }
        }
        var targets = graph.find(tenant, weights.values().stream().flatMap(m -> m.keySet().stream()).distinct().toList());
        for (int i = 0; i < experts.size(); i++) {
            var x = experts.get(i);
            var related = weights.getOrDefault(x.personId(), Map.of()).entrySet().stream()
                    .sorted(Map.Entry.<UUID, Double>comparingByValue().reversed())
                    .map(en -> targets.get(en.getKey())).filter(Objects::nonNull).limit(4).map(KnowledgeGraph::ref).toList();
            experts.set(i, new Expert(x.personId(), x.name(), x.title(), x.team(), x.email(), x.strength(), x.score(),
                    x.reasons(), related));
        }
    }

    private static Map<UUID, String> names(List<Entity> entities) {
        var out = new HashMap<UUID, String>();
        entities.forEach(e -> out.put(e.id(), e.name()));
        return out;
    }

    /** One person's evidence, document by document. */
    private final class Person {

        private final Map<UUID, Document> documents = new LinkedHashMap<>();

        void add(GraphRepository.Evidence v, String topic, String viaProject) {
            var d = documents.computeIfAbsent(v.documentId(), k -> new Document());
            if (viaProject != null) {
                // indirect evidence never replaces direct evidence from the same document
                if (d.kinds.isEmpty() && d.messages == 0) {
                    d.viaProject = viaProject;
                    d.indirectKinds.add(v.kind());
                }
            } else {
                d.viaProject = null;
                if (v.kind() == EvidenceKind.PARTICIPATED) {
                    d.messages++;
                } else {
                    d.kinds.add(v.kind());
                }
            }
            if (topic != null) {
                d.topics.add(topic);
            }
            if (d.best == null || v.weight() > d.best.weight()) {
                d.best = v;
            }
        }

        Expert expert(Entity person, Visibility vis) {
            // the order uses fresh evidence (decayed by age); the label says how much evidence there is
            double score = 0;
            double indirect = 0;
            double evidence = 0;
            double indirectEvidence = 0;
            int directDocuments = 0;
            int strongDocuments = 0;
            var ranked = new ArrayList<Map.Entry<UUID, Double>>();
            for (var entry : documents.entrySet()) {
                var d = entry.getValue();
                double points = d.points();
                if (points <= 0) {
                    continue;
                }
                var info = vis.info(entry.getKey());
                Instant updated = info != null && info.updatedAt() != null ? info.updatedAt() : d.best.observedAt();
                double capped = Math.min(points, props.documentCap());
                points = capped * recency(updated);
                if (d.viaProject != null) {
                    indirect += points;
                    indirectEvidence += capped;
                } else {
                    score += points;
                    evidence += capped;
                }
                if (d.viaProject == null) {
                    directDocuments++;
                    if (d.kinds.stream().anyMatch(Strength.DIRECT::contains)) {
                        strongDocuments++;
                    }
                }
                ranked.add(Map.entry(entry.getKey(), points));
            }
            if (ranked.isEmpty()) {
                return null;
            }
            // having worked on a project that uses something is a hint, never good evidence on its own
            double diversity = Math.min(props.diversityCap(), props.diversityBonus() * Math.max(0, directDocuments - 1));
            score += Math.min(indirect, props.goodScore() - 0.5) + diversity;
            evidence += Math.min(indirectEvidence, props.goodScore() - 0.5) + diversity;
            ranked.sort(Map.Entry.<UUID, Double>comparingByValue().reversed());
            var reasons = new ArrayList<Reason>();
            for (var entry : ranked.subList(0, Math.min(REASONS, ranked.size()))) {
                var info = vis.info(entry.getKey());
                var d = documents.get(entry.getKey());
                reasons.add(new Reason(d.text(info == null ? "a document" : info.title()), d.kind(), entry.getKey(),
                        info == null ? null : info.title(), info == null ? null : info.source(),
                        info == null ? null : info.docType(), d.best.passage(), info == null ? null : info.updatedAt()));
            }
            var attributes = person.attributes();
            return new Expert(person.id(), person.name(), string(attributes.get("title")), string(attributes.get("team")),
                    string(attributes.get("email")), Strength.of(evidence, strongDocuments, props),
                    Math.round(score * 10) / 10.0, reasons, List.of());
        }

        private double recency(Instant updated) {
            if (updated == null) {
                return 1;
            }
            double days = Math.max(0, Duration.between(updated, clock.instant()).toDays());
            return Math.pow(0.5, days / Math.max(1, props.halfLife().toDays()));
        }
    }

    private final class Document {

        final Set<EvidenceKind> kinds = EnumSet.noneOf(EvidenceKind.class);
        final Set<EvidenceKind> indirectKinds = EnumSet.noneOf(EvidenceKind.class);
        final Set<String> topics = new LinkedHashSet<>();
        int messages;
        String viaProject;
        GraphRepository.Evidence best;

        double points() {
            if (viaProject != null) {
                return props.indirectFactor() * indirectKinds.stream().mapToDouble(props::weight).sum();
            }
            var weights = new ArrayList<Double>(kinds.stream().map(props::weight).toList());
            if (messages > 0) {
                weights.add(props.weight(EvidenceKind.PARTICIPATED) + Math.min(1.0, 0.25 * (messages - 1)));
            }
            return Strength.documentPoints(weights);
        }

        EvidenceKind kind() {
            if (viaProject != null) {
                return indirectKinds.stream().findFirst().orElse(EvidenceKind.DESCRIBED);
            }
            return kinds.stream().findFirst().orElse(EvidenceKind.PARTICIPATED);
        }

        String text(String title) {
            String quoted = "'" + title + "'";
            if (viaProject != null) {
                return "Worked on " + viaProject + ", which uses " + KnowledgeGraph.join(List.copyOf(topics)) + " (" + quoted + ")";
            }
            return switch (kind()) {
                case OWNER -> "Named as an owner in " + quoted;
                case ASSIGNED -> "Assigned " + quoted;
                case AUTHORED -> "Wrote " + quoted;
                case DECIDED -> "Took part in the decision in " + quoted;
                case REPORTED -> "Reported " + quoted;
                default -> "Discussed " + KnowledgeGraph.join(List.copyOf(topics)) + " in " + quoted + " (" + messages
                        + (messages == 1 ? " message)" : " messages)");
            };
        }
    }

    private static String string(Object o) {
        return o == null ? null : o.toString();
    }
}
