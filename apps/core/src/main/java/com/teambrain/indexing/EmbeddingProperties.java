package com.teambrain.indexing;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param provider          ollama | openai | hashing | none. "hashing" is a deterministic
 *                          bag-of-words embedder for tests and offline development: it captures word
 *                          overlap, not meaning, and is labelled as such everywhere.
 * @param model             model name sent to the provider (and stored with every vector)
 * @param dimensions        must equal the chunk.embedding column (checked at startup)
 * @param baseUrl           provider endpoint
 * @param apiKey            OpenAI-compatible providers only; from the environment, never logged
 * @param documentPrefix    text prepended to documents (nomic-embed-text wants "search_document: "); nomic's
 *                          task prefixes are dropped for other models (e.g. paraphrase-multilingual), which
 *                          would only embed them as words
 * @param queryPrefix       text prepended to queries ("search_query: ")
 * @param batchSize         texts per request
 * @param timeout           per request
 * @param maxRetries        retries of transient failures (connection, 429, 5xx)
 * @param requestsPerSecond client-side rate limit
 */
@ConfigurationProperties("teambrain.embeddings")
public record EmbeddingProperties(String provider, String model, int dimensions, String baseUrl, String apiKey,
        String documentPrefix, String queryPrefix, int batchSize, Duration timeout, int maxRetries,
        double requestsPerSecond) {

    public EmbeddingProperties {
        boolean nomic = model != null && model.startsWith("nomic-embed");
        if (!nomic && documentPrefix != null && documentPrefix.startsWith("search_document:")) {
            documentPrefix = "";
        }
        if (!nomic && queryPrefix != null && queryPrefix.startsWith("search_query:")) {
            queryPrefix = "";
        }
    }
}
