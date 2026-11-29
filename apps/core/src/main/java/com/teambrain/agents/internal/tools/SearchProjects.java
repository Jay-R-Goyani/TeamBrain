package com.teambrain.agents.internal.tools;

import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.tools.Inputs.Query;
import com.teambrain.agents.internal.tools.SearchEntities.Entities;
import com.teambrain.graph.EntityType;
import com.teambrain.graph.KnowledgeGraph;
import com.teambrain.graph.KnowledgeGraph.EntityRef;
import java.util.ArrayList;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Projects and services whose name matches, visible to the requester. */
@Component
public class SearchProjects implements Tool<Query, Entities> {

    private final KnowledgeGraph graph;

    SearchProjects(KnowledgeGraph graph) {
        this.graph = graph;
    }

    @Override
    public String name() {
        return "SearchProjects";
    }

    @Override
    public String description() {
        return "Find projects and services by name in the knowledge graph.";
    }

    @Override
    public Class<Query> inputType() {
        return Query.class;
    }

    @Override
    public Risk risk() {
        return Risk.READ;
    }

    @Override
    public String activity(Query input) {
        return "Identifying the project";
    }

    @Override
    public Entities run(Context context, Query input) {
        var out = new ArrayList<EntityRef>(graph.search(context.user().ref(), input.query(), EntityType.PROJECT, input.limit()));
        out.addAll(graph.search(context.user().ref(), input.query(), EntityType.SERVICE, input.limit()));
        return new Entities(out.size() > input.limit() ? out.subList(0, input.limit()) : out);
    }

    @Override
    public Map<String, Object> summarize(Entities output) {
        return Map.of("entities", output.entities().size(), "ids", output.entities().stream().map(e -> e.id().toString()).toList());
    }
}
