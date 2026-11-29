package com.teambrain.agents.internal.tools;

import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.tools.Inputs.DocumentId;
import com.teambrain.agents.internal.tools.Inputs.TwoDocuments;
import com.teambrain.agents.internal.tools.RetrieveDocument.Document;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Two readable documents side by side, for the answer to compare. Either one unreadable is simply absent. */
@Component
public class CompareDocuments implements Tool<TwoDocuments, CompareDocuments.Comparison> {

    public record Comparison(Document first, Document second) {
    }

    private final RetrieveDocument retrieve;

    CompareDocuments(RetrieveDocument retrieve) {
        this.retrieve = retrieve;
    }

    @Override
    public String name() {
        return "CompareDocuments";
    }

    @Override
    public String description() {
        return "Read two documents the requester may open, to compare what they say.";
    }

    @Override
    public Class<TwoDocuments> inputType() {
        return TwoDocuments.class;
    }

    @Override
    public Risk risk() {
        return Risk.READ;
    }

    @Override
    public String activity(TwoDocuments input) {
        return "Reading both documents";
    }

    @Override
    public Comparison run(Context context, TwoDocuments input) {
        return new Comparison(retrieve.run(context, new DocumentId(input.first(), null)),
                retrieve.run(context, new DocumentId(input.second(), null)));
    }

    @Override
    public Map<String, Object> summarize(Comparison output) {
        return Map.of("first", output.first().found(), "second", output.second().found());
    }
}
