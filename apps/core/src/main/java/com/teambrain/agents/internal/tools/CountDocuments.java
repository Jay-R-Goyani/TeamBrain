package com.teambrain.agents.internal.tools;

import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.tools.Inputs.CountRequest;
import com.teambrain.search.SearchService;
import com.teambrain.search.SearchService.CountFilter;
import com.teambrain.search.SearchService.Tally;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Counts the documents (tickets, pages, threads) the requester can read that match a filter, optionally
 * grouped by status, priority, team, project and the like. Every counted document passes the same two
 * permission checks as search; nothing the user can't read changes a number.
 */
@Component
public class CountDocuments implements Tool<CountRequest, CountDocuments.Counted> {

    public record Counted(CountRequest request, Tally tally) {
    }

    private final SearchService search;

    CountDocuments(SearchService search) {
        this.search = search;
    }

    @Override
    public String name() {
        return "CountDocuments";
    }

    @Override
    public String description() {
        return "Count the tickets, pages or threads the requester may read that match filters, optionally grouped.";
    }

    @Override
    public Class<CountRequest> inputType() {
        return CountRequest.class;
    }

    @Override
    public Risk risk() {
        return Risk.READ;
    }

    @Override
    public String activity(CountRequest input) {
        return "Counting matching items";
    }

    @Override
    public Counted run(Context context, CountRequest input) {
        var query = new CountFilter(input.docTypes(), input.where(), input.createdAfter(), input.createdBefore(),
                input.text(), input.groupBy());
        return new Counted(input, search.count(context.user().ref(), query, 3));
    }

    @Override
    public Map<String, Object> summarize(Counted output) {
        var out = new LinkedHashMap<String, Object>();
        out.put("total", output.tally().total());
        out.put("groups", output.tally().groups().size());
        out.put("partial", output.tally().partial());
        out.put("documents", output.tally().examples().stream().map(Object::toString).toList());
        return out;
    }
}
