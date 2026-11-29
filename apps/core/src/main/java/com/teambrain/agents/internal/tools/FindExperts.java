package com.teambrain.agents.internal.tools;

import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.tools.Inputs.Query;
import com.teambrain.graph.ExpertFinder;
import com.teambrain.graph.ExpertFinder.Expert;
import java.util.Map;
import org.springframework.stereotype.Component;

/** The Expert Finder: people ranked by evidence the requester can read. */
@Component
public class FindExperts implements Tool<Query, ExpertFinder.Result> {

    private final ExpertFinder experts;

    FindExperts(ExpertFinder experts) {
        this.experts = experts;
    }

    @Override
    public String name() {
        return "FindExperts";
    }

    @Override
    public String description() {
        return "People with demonstrated experience in a technology, project, topic or incident, with the evidence for each.";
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
        return "Finding people with relevant experience";
    }

    @Override
    public ExpertFinder.Result run(Context context, Query input) {
        return experts.find(context.user().ref(), input.query(), Math.min(input.limit(), 5));
    }

    @Override
    public Map<String, Object> summarize(ExpertFinder.Result output) {
        return Map.of("experts", output.experts().size(), "insufficient", output.insufficient(),
                "people", output.experts().stream().map(Expert::personId).map(Object::toString).toList());
    }
}
