package com.teambrain.graph;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Knowledge graph settings ({@code teambrain.graph.*}). The expert weights and thresholds are a
 * documented heuristic (docs/architecture/knowledge-graph.md), not a measured probability.
 *
 * @param weights          points per piece of evidence, by kind ({@code mentioned} should stay 0)
 * @param documentCap      most points one document can add for one person and topic
 * @param halfLife         evidence loses half its weight over this period
 * @param diversityBonus   extra points per additional independent document (capped at {@code diversityCap})
 * @param indirectFactor   share of a project's evidence that counts towards its technologies
 * @param strongScore      score for "strong evidence" (also needs two documents with direct evidence)
 * @param goodScore        score for "good evidence"; below it, "limited evidence"
 * @param maxEvidenceDocuments documents permission-checked per query, strongest first
 */
@ConfigurationProperties("teambrain.graph")
public record GraphProperties(int batchSize, int maxAttempts, Duration retryBackoff, Duration directoryRefresh,
        int maxResults, int maxEvidenceDocuments, int requestsPerMinute, Map<String, Double> weights, double documentCap,
        Duration halfLife, double diversityBonus, double diversityCap, double indirectFactor, double strongScore,
        double goodScore) {

    public double weight(EvidenceKind kind) {
        return weights.getOrDefault(kind.code(), 0.0);
    }
}
