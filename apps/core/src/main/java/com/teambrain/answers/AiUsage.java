package com.teambrain.answers;

import com.teambrain.answers.ChatProvider.Usage;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Token accounting for every model call: one {@code ai_usage} row (tenant, user, feature, model,
 * token counts, latency; never the question or answer) and the {@code teambrain.ai.tokens} metric.
 * Workspace admins see the totals; operators see the metric per model.
 */
@Service
public class AiUsage {

    private static final Logger log = LoggerFactory.getLogger(AiUsage.class);

    private final JdbcClient jdbc;
    private final MeterRegistry meters;
    private final AnswerProperties props;
    private final Clock clock;

    AiUsage(JdbcClient jdbc, MeterRegistry meters, AnswerProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.meters = meters;
        this.props = props;
        this.clock = clock;
    }

    public record ModelUsage(String model, long calls, long promptTokens, long completionTokens, long estimatedCalls,
            long averageLatencyMs) {
    }

    public record Summary(Instant since, long calls, long promptTokens, long completionTokens, long activeUsers,
            List<ModelUsage> byModel) {
    }

    void record(UUID tenantId, UUID userId, String feature, String model, Usage usage, long latencyMs) {
        meters.counter("teambrain.ai.tokens", "model", model, "kind", "prompt").increment(usage.promptTokens());
        meters.counter("teambrain.ai.tokens", "model", model, "kind", "completion").increment(usage.completionTokens());
        meters.counter("teambrain.ai.calls", "model", model, "feature", feature).increment();
        try {
            jdbc.sql("""
                    INSERT INTO ai_usage (tenant_id, user_id, feature, model, prompt_tokens, completion_tokens, estimated,
                        latency_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(tenantId, userId, feature, model, usage.promptTokens(), usage.completionTokens(),
                            usage.estimated(), (int) Math.min(latencyMs, Integer.MAX_VALUE))
                    .update();
        } catch (RuntimeException e) {
            // accounting must never cost the user their answer
            log.warn("Could not record AI usage: {}", e.getClass().getSimpleName());
        }
    }

    /** A workspace's model usage since {@code since}. */
    public Summary summary(UUID tenantId, Instant since) {
        var models = jdbc.sql("""
                SELECT model, count(*) AS calls, coalesce(sum(prompt_tokens), 0) AS prompt,
                       coalesce(sum(completion_tokens), 0) AS completion, count(*) FILTER (WHERE estimated) AS estimated,
                       coalesce(avg(latency_ms), 0)::bigint AS latency
                FROM ai_usage WHERE tenant_id = ? AND occurred_at >= ? GROUP BY model ORDER BY calls DESC""")
                .params(tenantId, Timestamp.from(since))
                .query((rs, n) -> new ModelUsage(rs.getString("model"), rs.getLong("calls"), rs.getLong("prompt"),
                        rs.getLong("completion"), rs.getLong("estimated"), rs.getLong("latency")))
                .list();
        long users = jdbc.sql("SELECT count(DISTINCT user_id) FROM ai_usage WHERE tenant_id = ? AND occurred_at >= ?")
                .params(tenantId, Timestamp.from(since)).query(Long.class).single();
        return new Summary(since, models.stream().mapToLong(ModelUsage::calls).sum(),
                models.stream().mapToLong(ModelUsage::promptTokens).sum(),
                models.stream().mapToLong(ModelUsage::completionTokens).sum(), users, models);
    }

    @Scheduled(cron = "${teambrain.answers.retention-cron:0 30 3 * * *}")
    void purge() {
        Duration keep = props.usageRetention();
        int n = jdbc.sql("DELETE FROM ai_usage WHERE occurred_at < ?").param(Timestamp.from(clock.instant().minus(keep)))
                .update();
        if (n > 0) {
            log.info("Deleted {} AI usage rows older than {}", n, keep);
        }
    }
}
