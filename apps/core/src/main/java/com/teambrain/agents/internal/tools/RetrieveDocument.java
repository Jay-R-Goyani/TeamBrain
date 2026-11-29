package com.teambrain.agents.internal.tools;

import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.tools.Inputs.DocumentId;
import com.teambrain.search.SearchService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** One readable document's text (first passages, or around the one asked for); empty when not readable. */
@Component
public class RetrieveDocument implements Tool<DocumentId, RetrieveDocument.Document> {

    static final int PASSAGES = 6;

    public record PassageText(int passage, String section, String text) {
    }

    public record Document(UUID documentId, String title, String source, String docType, String url, List<PassageText> passages,
            boolean found) {
    }

    private final SearchService search;

    RetrieveDocument(SearchService search) {
        this.search = search;
    }

    @Override
    public String name() {
        return "RetrieveDocument";
    }

    @Override
    public String description() {
        return "Read a document the requester may open, by id (the same preview the Search page shows).";
    }

    @Override
    public Class<DocumentId> inputType() {
        return DocumentId.class;
    }

    @Override
    public Risk risk() {
        return Risk.READ;
    }

    @Override
    public String activity(DocumentId input) {
        return "Reading a document";
    }

    @Override
    public Document run(Context context, DocumentId input) {
        return search.preview(context.user().ref(), input.documentId(), input.passage(), null).map(p -> {
            int focus = input.passage() == null ? 0 : Math.max(0, input.passage() - 1);
            var all = p.passages();
            int from = Math.min(focus, Math.max(0, all.size() - PASSAGES));
            var window = all.subList(from, Math.min(all.size(), from + PASSAGES));
            return new Document(p.documentId(), p.title(), p.source(), p.docType(), p.url(),
                    window.stream().map(x -> new PassageText(x.passage(), x.section(), x.text())).toList(), true);
        }).orElse(new Document(input.documentId(), null, null, null, null, List.of(), false));
    }

    @Override
    public Map<String, Object> summarize(Document output) {
        return Map.of("documentId", output.documentId().toString(), "found", output.found(), "passages",
                output.passages().size());
    }
}
