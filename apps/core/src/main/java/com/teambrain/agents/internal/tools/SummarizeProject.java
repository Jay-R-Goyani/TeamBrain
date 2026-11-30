package com.teambrain.agents.internal.tools;

import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.tools.Inputs.EntityId;
import com.teambrain.graph.EntityType;
import com.teambrain.graph.KnowledgeGraph;
import com.teambrain.graph.KnowledgeGraph.EntityRef;
import com.teambrain.graph.KnowledgeGraph.EntityView;
import com.teambrain.graph.KnowledgeGraph.RelationshipView;
import com.teambrain.graph.Relation;
import com.teambrain.graph.Strength;
import com.teambrain.search.SearchService.PassageAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * What the graph knows about one project or service, sorted into owners, team, technologies, people,
 * incidents and decisions, with the passages behind the strongest facts. Uncertain relationships
 * (limited evidence) are kept apart so the answer can say so.
 */
@Component
public class SummarizeProject implements Tool<EntityId, SummarizeProject.Summary> {

    /** {@code latest}: the newest source behind the fact, so an outdated one can be told apart (null: undated). */
    public record Fact(EntityRef entity, Strength strength, java.time.Instant latest) {
    }

    public record Summary(EntityRef project, List<Fact> owners, List<Fact> teams, List<Fact> technologies, List<Fact> people,
            List<Fact> incidents, List<Fact> decisions, List<PassageAddress> evidence, boolean found) {
    }

    private final KnowledgeGraph graph;

    SummarizeProject(KnowledgeGraph graph) {
        this.graph = graph;
    }

    @Override
    public String name() {
        return "SummarizeProject";
    }

    @Override
    public String description() {
        return "Who owns a project or service, which team, what it uses, who works on it, its incidents and decisions.";
    }

    @Override
    public Class<EntityId> inputType() {
        return EntityId.class;
    }

    @Override
    public Risk risk() {
        return Risk.READ;
    }

    @Override
    public String activity(EntityId input) {
        return "Summarizing what's known about the project";
    }

    @Override
    public Summary run(Context context, EntityId input) {
        var view = graph.entity(context.user().ref(), input.entityId()).orElse(null);
        if (view == null || !(view.type() == EntityType.PROJECT || view.type() == EntityType.SERVICE)) {
            return new Summary(null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), false);
        }
        var owners = new ArrayList<Fact>();
        var teams = new ArrayList<Fact>();
        var technologies = new ArrayList<Fact>();
        var people = new ArrayList<Fact>();
        var incidents = new ArrayList<Fact>();
        var decisions = new ArrayList<Fact>();
        var evidence = new LinkedHashSet<PassageAddress>();
        for (var r : view.relationships()) {
            var latest = r.evidence().stream().map(v -> v.updatedAt()).filter(java.util.Objects::nonNull)
                    .max(java.util.Comparator.naturalOrder()).orElse(null);
            var fact = new Fact(r.other(), r.strength(), latest);
            switch (r.type()) {
                case OWNS -> owners.add(fact);
                case OWNED_BY -> teams.add(fact);
                case USES -> technologies.add(fact);
                case WORKED_ON -> people.add(fact);
                case AFFECTS -> (r.other().type() == EntityType.INCIDENT ? incidents : decisions).add(fact);
                default -> {
                }
            }
            if (r.type() != Relation.MENTIONED) {
                for (var v : r.evidence()) {
                    if (v.documentId() != null && v.passage() != null && evidence.size() < 8) {
                        evidence.add(new PassageAddress(v.documentId(), v.passage()));
                    }
                }
            }
        }
        return new Summary(ref(view), owners, teams, technologies, people, incidents, decisions, List.copyOf(evidence), true);
    }

    static EntityRef ref(EntityView v) {
        return new EntityRef(v.id(), v.type(), v.name(), v.detail());
    }

    static List<RelationshipView> of(EntityView v, Relation relation) {
        return v.relationships().stream().filter(r -> r.type() == relation).toList();
    }

    @Override
    public Map<String, Object> summarize(Summary output) {
        return Map.of("found", output.found(), "owners", output.owners().size(), "technologies", output.technologies().size(),
                "people", output.people().size(), "incidents", output.incidents().size(), "evidence", output.evidence().size());
    }
}
