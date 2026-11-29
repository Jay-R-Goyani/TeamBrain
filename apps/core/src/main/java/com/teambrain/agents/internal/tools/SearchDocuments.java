package com.teambrain.agents.internal.tools;

import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.tools.Inputs.Query;
import com.teambrain.search.SearchService;
import com.teambrain.search.SearchService.SearchRequest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Permission-aware hybrid search: the same results the user would get on the Search page. */
@Component
public class SearchDocuments implements Tool<Query, SearchDocuments.Hits> {

    public record Hit(UUID documentId, String title, String source, String docType, String url, int passage, String snippet,
            Instant updatedAt) {
    }

    public record Hits(String query, List<Hit> hits) {
    }

    private final SearchService search;

    SearchDocuments(SearchService search) {
        this.search = search;
    }

    @Override
    public String name() {
        return "SearchDocuments";
    }

    @Override
    public String description() {
        return "Search the company's connected sources (pages, tickets, chats) the requester may read.";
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
        return "Searching company sources";
    }

    @Override
    public Hits run(Context context, Query input) {
        var response = search.search(context.user().ref(), SearchRequest.firstPage(input.query(), input.limit()));
        return new Hits(input.query(), response.results().stream().map(r -> new Hit(r.documentId(), r.title(), r.source(),
                r.docType(), r.url(), r.passage(), r.snippet().stream().map(SearchService.Segment::text)
                        .reduce("", String::concat), r.updatedAt())).toList());
    }

    @Override
    public Map<String, Object> summarize(Hits output) {
        return Map.of("results", output.hits().size(), "documents", output.hits().stream().map(h -> h.documentId().toString())
                .toList());
    }
}
