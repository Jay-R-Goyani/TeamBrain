package com.teambrain.search;

import java.util.List;

/**
 * Reorders the top fused candidates. Pluggable: "none" keeps fusion order; "lexical" is a
 * deterministic reranker (no model). A cross-encoder or hosted reranker would implement this too.
 */
public interface Reranker {

    record Candidate(Object key, String title, String heading, String text, double fusedScore) {
    }

    String name();

    /** Returns the candidates in the new order (same elements). */
    List<Candidate> rerank(String query, List<String> terms, List<Candidate> candidates);
}
