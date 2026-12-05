package com.teambrain.indexing.internal;

import com.teambrain.indexing.EmbeddingProperties;
import com.teambrain.indexing.EmbeddingProvider;
import com.teambrain.indexing.IndexingProperties;
import com.teambrain.indexing.OcrProperties;
import com.teambrain.shared.ModelHttp;
import com.teambrain.shared.Traces;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({IndexingProperties.class, EmbeddingProperties.class, OcrProperties.class})
class IndexingConfiguration {

    // no bean for provider "none": Embeddings then runs disabled
    @Bean
    @ConditionalOnExpression("'${teambrain.embeddings.provider}' != 'none'")
    EmbeddingProvider embeddingProvider(EmbeddingProperties props, JsonMapper json, Traces traces) {
        var http = new ModelHttp(json, props.timeout(), props.maxRetries(), traces);
        return switch (props.provider()) {
            case "ollama" -> new OllamaEmbeddingProvider(http, props.baseUrl(), props.model(), props.dimensions());
            case "openai" -> {
                if (props.apiKey() == null || props.apiKey().isBlank()) {
                    throw new IllegalStateException("teambrain.embeddings.api-key is required for the openai provider");
                }
                yield new OpenAiEmbeddingProvider(http, props.baseUrl(), props.apiKey(), props.model(), props.dimensions());
            }
            case "hashing" -> new HashingEmbeddingProvider(props.dimensions());
            default -> throw new IllegalStateException("unknown teambrain.embeddings.provider: " + props.provider());
        };
    }
}
