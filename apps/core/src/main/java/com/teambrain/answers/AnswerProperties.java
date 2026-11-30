package com.teambrain.answers;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param provider          ollama | openai | extractive. "extractive" uses no model: it quotes the
 *                          best matching retrieved sentences with citations (deterministic; tests,
 *                          evaluation baseline, and the fallback when no model is configured)
 * @param model             chat model name
 * @param baseUrl           provider endpoint
 * @param apiKey            OpenAI-compatible providers only (environment, never logged)
 * @param timeout           per model call
 * @param maxRetries        retries of transient model errors
 * @param temperature       0 for repeatable, sober answers
 * @param maxEvidence       passages given to the model
 * @param perDocument       at most this many passages from one document
 * @param contextChars      total characters of evidence in the prompt
 * @param historyTurns      earlier questions of the conversation used for follow-ups
 * @param retention         conversations untouched for longer are deleted
 * @param requestsPerMinute per-user limit
 * @param contextTokens     context window requested from the model (Ollama num_ctx); must hold the prompt
 * @param maxOutputTokens   longest answer the model may write (num_predict / max_tokens)
 * @param maxPromptChars    whole prompt (rules, sources, notes, history, question); sources are trimmed to fit
 * @param maxConcurrentGenerations model calls in flight on this instance, across all users
 * @param usageRetention    how long per-call usage rows (tokens, model; no content) are kept
 */
@ConfigurationProperties("teambrain.answers")
public record AnswerProperties(String provider, String model, String baseUrl, String apiKey, Duration timeout,
        int maxRetries, double temperature, int maxEvidence, int perDocument, int contextChars, int historyTurns,
        Duration retention, int requestsPerMinute, int contextTokens, int maxOutputTokens, int maxPromptChars,
        int maxConcurrentGenerations, Duration usageRetention) {

    public AnswerProperties {
        contextTokens = contextTokens > 0 ? contextTokens : 8192;
        maxOutputTokens = maxOutputTokens > 0 ? maxOutputTokens : 1024;
        maxPromptChars = maxPromptChars > 0 ? maxPromptChars : 24_000;
        maxConcurrentGenerations = maxConcurrentGenerations > 0 ? maxConcurrentGenerations : 4;
        usageRetention = usageRetention != null ? usageRetention : Duration.ofDays(400);
    }
}
