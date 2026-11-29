package com.teambrain.search.internal;

import com.teambrain.search.Reranker;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Deterministic reranker (no model): on top of the fused score, boosts candidates whose title
 * contains the query's terms (a title is what a document is about; a body can merely mention
 * something) and, less, whose passage covers them. Cheap, explainable, and a baseline for the
 * evaluation; not a substitute for a trained cross-encoder.
 */
public class LexicalReranker implements Reranker {

    @Override
    public String name() {
        return "lexical";
    }

    @Override
    public List<Candidate> rerank(String query, List<String> terms, List<Candidate> candidates) {
        var distinct = terms.stream().filter(t -> t.length() > 2).distinct().toList();
        if (distinct.isEmpty()) {
            return candidates;
        }
        record Scored(Candidate c, double score) {
        }
        var scored = new ArrayList<Scored>();
        double top = candidates.stream().mapToDouble(Candidate::fusedScore).max().orElse(1);
        for (Candidate c : candidates) {
            String text = c.text() == null ? "" : c.text().toLowerCase(Locale.ROOT);
            String title = c.title() == null ? "" : c.title().toLowerCase(Locale.ROOT);
            String heading = c.heading() == null ? "" : c.heading().toLowerCase(Locale.ROOT);
            double body = (double) distinct.stream().filter(text::contains).count() / distinct.size();
            double inTitle = (double) distinct.stream().filter(title::contains).count() / distinct.size();
            double inHeading = (double) distinct.stream().filter(heading::contains).count() / distinct.size();
            scored.add(new Scored(c, 0.45 * (c.fusedScore() / top) + 0.15 * body + 0.3 * inTitle + 0.1 * inHeading));
        }
        scored.sort(Comparator.comparingDouble(Scored::score).reversed());
        return scored.stream().map(Scored::c).toList();
    }
}
