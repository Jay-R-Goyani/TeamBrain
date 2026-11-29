package com.teambrain.graph;

import com.fasterxml.jackson.annotation.JsonValue;
import com.teambrain.graph.internal.GraphRepository.Evidence;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * How well a relationship (or an expert) is supported, for people to read: not a probability.
 * Strong needs the score and direct evidence (owner, assignee, author or decision) in at least two
 * separate documents: owning one design that uses Kafka isn't strong evidence of Kafka experience.
 * Mentions never add anything.
 */
public enum Strength {
    STRONG, GOOD, LIMITED;

    static final Set<EvidenceKind> DIRECT = Set.of(EvidenceKind.OWNER, EvidenceKind.ASSIGNED, EvidenceKind.AUTHORED,
            EvidenceKind.DECIDED);

    @JsonValue
    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    static Strength of(double score, int directDocuments, GraphProperties props) {
        if (score >= props.strongScore() && directDocuments >= 2) {
            return STRONG;
        }
        return score >= props.goodScore() ? GOOD : LIMITED;
    }

    /** A relationship's strength from the evidence the user can see (directory facts are authoritative). */
    static Strength of(List<Evidence> evidence, GraphProperties props) {
        if (evidence.stream().anyMatch(v -> v.kind() == EvidenceKind.DIRECTORY)) {
            return STRONG;
        }
        var perDocument = new HashMap<UUID, List<Double>>();
        var directDocuments = new HashSet<UUID>();
        for (var v : evidence) {
            if (v.kind() != EvidenceKind.MENTIONED) {
                perDocument.computeIfAbsent(v.documentId(), k -> new ArrayList<>()).add(v.weight());
                if (DIRECT.contains(v.kind())) {
                    directDocuments.add(v.documentId());
                }
            }
        }
        double score = perDocument.values().stream().mapToDouble(w -> Math.min(documentPoints(w), props.documentCap())).sum();
        return of(score, directDocuments.size(), props);
    }

    /**
     * One document's support from several pieces of evidence: the strongest counts fully, the rest a
     * quarter each. The author who is also listed as owner didn't do the work twice.
     */
    static double documentPoints(Collection<Double> weights) {
        double max = weights.stream().mapToDouble(Double::doubleValue).max().orElse(0);
        double sum = weights.stream().mapToDouble(Double::doubleValue).sum();
        return max + 0.25 * (sum - max);
    }
}
