package com.teambrain.answers.internal;

import com.teambrain.answers.AnswerProperties;
import com.teambrain.answers.ChatProvider;
import com.teambrain.shared.ModelHttp;
import com.teambrain.shared.Traces;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AnswerProperties.class)
class AnswersConfiguration {

    @Bean
    ChatProvider chatProvider(AnswerProperties props, JsonMapper json, Traces traces) {
        var http = new ModelHttp(json, props.timeout(), props.maxRetries(), traces);
        return switch (props.provider()) {
            case "ollama" -> new OllamaChatProvider(http, props.baseUrl(), props.model(), props.temperature(),
                    props.contextTokens(), props.maxOutputTokens());
            case "openai" -> {
                if (props.apiKey() == null || props.apiKey().isBlank()) {
                    throw new IllegalStateException("teambrain.answers.api-key is required for the openai provider");
                }
                yield new OpenAiChatProvider(http, props.baseUrl(), props.apiKey(), props.model(), props.temperature(),
                        props.maxOutputTokens());
            }
            case "extractive" -> new ExtractiveProvider();
            default -> throw new IllegalStateException("unknown teambrain.answers.provider: " + props.provider());
        };
    }
}
