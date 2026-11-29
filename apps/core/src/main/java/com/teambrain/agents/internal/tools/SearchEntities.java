package com.teambrain.agents.internal.tools;

import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.tools.Inputs.EntityQuery;
import com.teambrain.graph.EntityType;
import com.teambrain.graph.KnowledgeGraph;
import com.teambrain.graph.KnowledgeGraph.EntityRef;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Knowledge-graph entities (people, teams, projects, services, technologies, incidents...) the requester may see. */
@Component
public class SearchEntities implements Tool<EntityQuery, SearchEntities.Entities> {

    public record Entities(List<EntityRef> entities) {
    }

    private final KnowledgeGraph graph;

    SearchEntities(KnowledgeGraph graph) {
        this.graph = graph;
    }

    @Override
    public String name() {
        return "SearchEntities";
    }

    @Override
    public String description() {
        return "Find knowledge-graph entities by name: projects, services, technologies, teams, people, incidents, decisions.";
    }

    @Override
    public Class<EntityQuery> inputType() {
        return EntityQuery.class;
    }

    @Override
    public Risk risk() {
        return Risk.READ;
    }

    @Override
    public String activity(EntityQuery input) {
        return "Looking up the knowledge graph";
    }

    @Override
    public Entities run(Context context, EntityQuery input) {
        var type = input.type() == null ? null : EntityType.valueOf(input.type());
        return new Entities(graph.search(context.user().ref(), input.query(), type, input.limit()));
    }

    @Override
    public Map<String, Object> summarize(Entities output) {
        return Map.of("entities", output.entities().size(), "ids", output.entities().stream().map(e -> e.id().toString()).toList());
    }
}
