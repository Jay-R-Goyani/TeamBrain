package com.teambrain.search;

import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param candidates      chunks fetched from each retriever before fusion
 * @param rrfK            reciprocal rank fusion constant (60 is the usual choice)
 * @param keywordWeight   weight of the keyword ranking in fusion
 * @param semanticWeight  weight of the semantic ranking in fusion
 * @param semanticMinScore cosine similarity below which a semantic hit is ignored (vector search always
 *                        returns its nearest neighbours, related or not); depends on the model
 * @param reranker        none | lexical (deterministic term-coverage reranker)
 * @param rerankTop       how many fused documents the reranker reorders
 * @param maxPageSize     largest page a client can ask for
 * @param synonyms        query expansion for the keyword retriever: term → alternatives
 * @param requestsPerMinute per-user limit for search and suggest calls
 */
@ConfigurationProperties("teambrain.search")
public record SearchProperties(int candidates, int rrfK, double keywordWeight, double semanticWeight,
        double semanticMinScore, String reranker,
        int rerankTop, int maxPageSize, Map<String, List<String>> synonyms, int requestsPerMinute) {

    public SearchProperties {
        synonyms = synonyms == null ? Map.of() : Map.copyOf(synonyms);
    }
}
