package com.teambrain.search.internal;

import com.teambrain.search.Reranker;
import com.teambrain.search.SearchProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SearchProperties.class)
class SearchConfiguration {

    // reranker "none": no bean, fusion order is final
    @Bean
    @ConditionalOnProperty(name = "teambrain.search.reranker", havingValue = "lexical")
    Reranker lexicalReranker() {
        return new LexicalReranker();
    }
}
