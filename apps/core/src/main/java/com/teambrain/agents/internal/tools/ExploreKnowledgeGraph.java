package com.teambrain.agents.internal.tools;

import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.tools.Inputs.EntityId;
import com.teambrain.graph.KnowledgeGraph;
import com.teambrain.graph.KnowledgeGraph.EntityView;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** One entity's relationships with their evidence, exactly as the entity page shows them to this user. */
@Component
public class ExploreKnowledgeGraph implements Tool<EntityId, ExploreKnowledgeGraph.Exploration> {

    public record Exploration(EntityView entity, boolean found) {
    }

    private final KnowledgeGraph graph;

    ExploreKnowledgeGraph(KnowledgeGraph graph) {
        this.graph = graph;
    }

    @Override
    public String name() {
        return "ExploreKnowledgeGraph";
    }

    @Override
    public String description() {
        return "The relationships of one entity (owners, team, technologies, people, incidents, decisions) with evidence.";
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
        return "Exploring relationships";
    }

    @Override
    public Exploration run(Context context, EntityId input) {
        return graph.entity(context.user().ref(), input.entityId()).map(e -> new Exploration(e, true))
                .orElse(new Exploration(null, false));
    }

    @Override
    public Map<String, Object> summarize(Exploration output) {
        return Map.of("found", output.found(), "relationships", output.found() ? output.entity().relationships().size() : 0,
                "entityId", output.found() ? output.entity().id().toString() : List.of());
    }
}
