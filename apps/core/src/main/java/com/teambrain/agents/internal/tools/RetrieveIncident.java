package com.teambrain.agents.internal.tools;

import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.tools.Inputs.Query;
import com.teambrain.agents.internal.tools.SearchDocuments.Hit;
import com.teambrain.graph.EntityType;
import com.teambrain.graph.KnowledgeGraph;
import com.teambrain.graph.KnowledgeGraph.EntityView;
import com.teambrain.search.SearchService;
import com.teambrain.search.SearchService.SearchRequest;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Incidents matching a question: the RCAs, incident tickets and threads search finds, and the
 * incident entities the graph extracted from them (who resolved them, what they affected).
 */
@Component
public class RetrieveIncident implements Tool<Query, RetrieveIncident.Incidents> {

    private static final Pattern INCIDENT_WORDS = Pattern.compile("(?i)\\b(incident|outage|rca|post-?mortem|root cause)\\b");

    public record Incidents(List<EntityView> incidents, List<Hit> documents) {
    }

    private final SearchService search;
    private final KnowledgeGraph graph;

    RetrieveIncident(SearchService search, KnowledgeGraph graph) {
        this.search = search;
        this.graph = graph;
    }

    @Override
    public String name() {
        return "RetrieveIncident";
    }

    @Override
    public String description() {
        return "Find incidents (RCAs, incident tickets, threads) about a service or problem, with who resolved them.";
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
        return "Looking for related incidents";
    }

    @Override
    public Incidents run(Context context, Query input) {
        var user = context.user().ref();
        String q = INCIDENT_WORDS.matcher(input.query()).find() ? input.query() : input.query() + " incident";
        var hits = new ArrayList<Hit>();
        for (var r : search.search(user, SearchRequest.firstPage(q, input.limit())).results()) {
            hits.add(new Hit(r.documentId(), r.title(), r.source(), r.docType(), r.url(), r.passage(),
                    r.snippet().stream().map(SearchService.Segment::text).reduce("", String::concat), r.updatedAt()));
        }
        var docs = hits.stream().map(Hit::documentId).distinct().toList();
        var incidents = new ArrayList<EntityView>();
        for (var ref : graph.entitiesIn(user, docs, EnumSet.of(EntityType.INCIDENT), 3)) {
            graph.entity(user, ref.id()).ifPresent(incidents::add);
        }
        // documents that only talk about incidents in general aren't this incident's documents
        var about = incidents.isEmpty() ? hits : hits.stream().filter(h -> incidentDocuments(incidents).contains(h.documentId()))
                .toList();
        return new Incidents(List.copyOf(incidents), about.isEmpty() ? hits : about);
    }

    private static List<UUID> incidentDocuments(List<EntityView> incidents) {
        var out = new ArrayList<UUID>();
        incidents.forEach(i -> i.relationships().forEach(r -> r.evidence().forEach(v -> {
            if (v.documentId() != null) {
                out.add(v.documentId());
            }
        })));
        return out;
    }

    @Override
    public Map<String, Object> summarize(Incidents output) {
        return Map.of("incidents", output.incidents().size(), "documents", output.documents().size(),
                "ids", output.incidents().stream().map(i -> i.id().toString()).toList());
    }
}
