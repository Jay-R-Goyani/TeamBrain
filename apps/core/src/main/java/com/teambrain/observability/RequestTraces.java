package com.teambrain.observability;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * A workspace's recent requests and the steps of each (Admin → Requests). Every read is scoped to
 * one workspace: a trace id of another workspace is simply not found.
 */
@Service
public class RequestTraces {

    private static final Logger log = LoggerFactory.getLogger(RequestTraces.class);
    private static final Pattern TRACE_ID = Pattern.compile("[0-9a-f]{32}");
    private static final TypeReference<Map<String, Object>> ATTRIBUTES = new TypeReference<>() {
    };
    /** The span name of one model call (see AnswerService). */
    public static final String LLM_CALL = "llm call";
    private static final int MAX_SPANS = 1000;

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final TraceProperties props;
    private final Clock clock;

    RequestTraces(JdbcClient jdbc, JsonMapper json, TraceProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.props = props;
        this.clock = clock;
    }

    /** One request: its route and outcome, and what its model calls cost. */
    public record Request(String traceId, String requestId, UUID userId, String name, String method, String route,
            Integer status, Instant startedAt, long durationMs, boolean error, int spans, int llmCalls, long llmMs,
            long promptTokens, long completionTokens, Long firstTokenMs, List<String> models) {
    }

    /** One step; {@code startMs} is from the start of the request. */
    public record Span(String spanId, String parentId, String name, double startMs, double durationMs, boolean error,
            Map<String, Object> attributes) {
    }

    public record Trace(Request request, List<Span> spans) {
    }

    /**
     * @param before   only requests that started earlier (paging)
     * @param userId   one user's requests
     * @param errors   only requests with a failed step
     * @param llm      only requests that called a model
     * @param minMs    only requests at least this slow
     * @param id       a trace id or the request id a user quoted
     */
    public record Filter(Instant before, UUID userId, boolean errors, boolean llm, Long minMs, String id) {

        public static Filter none() {
            return new Filter(null, null, false, false, null, null);
        }
    }

    public List<Request> recent(UUID tenantId, Filter filter, int limit) {
        var where = new StringBuilder("r.tenant_id = :tenant AND r.is_root AND r.started_at < :before");
        var params = new java.util.HashMap<String, Object>();
        params.put("tenant", tenantId);
        params.put("before", Timestamp.from(filter.before() == null ? clock.instant().plusSeconds(60) : filter.before()));
        if (filter.userId() != null) {
            where.append(" AND r.user_id = :user");
            params.put("user", filter.userId());
        }
        if (filter.errors()) {
            where.append(" AND a.any_error");
        }
        if (filter.llm()) {
            where.append(" AND a.llm_calls > 0");
        }
        if (filter.minMs() != null) {
            where.append(" AND r.duration_us >= :min");
            params.put("min", filter.minMs() * 1000);
        }
        if (filter.id() != null && !filter.id().isBlank()) {
            where.append(" AND (r.trace_id = :id OR r.request_id = :id)");
            params.put("id", filter.id().strip());
        }
        params.put("limit", Math.max(1, Math.min(limit, 200)));
        return jdbc.sql(SELECT_REQUESTS + " WHERE " + where + " ORDER BY r.started_at DESC LIMIT :limit")
                .params(params).query((rs, n) -> request(rs)).list();
    }

    public Optional<Trace> trace(UUID tenantId, String traceId) {
        if (traceId == null || !TRACE_ID.matcher(traceId).matches()) {
            return Optional.empty();
        }
        var request = jdbc.sql(SELECT_REQUESTS + " WHERE r.tenant_id = :tenant AND r.is_root AND r.trace_id = :trace")
                .param("tenant", tenantId).param("trace", traceId).query((rs, n) -> request(rs)).optional();
        if (request.isEmpty()) {
            return Optional.empty();
        }
        Instant start = request.get().startedAt();
        var spans = jdbc.sql("""
                SELECT span_id, parent_id, name, started_at, duration_us, error, attributes::text AS attributes
                FROM trace_span WHERE tenant_id = :tenant AND trace_id = :trace
                ORDER BY started_at, is_root DESC, span_id LIMIT :max""")
                .param("tenant", tenantId).param("trace", traceId).param("max", MAX_SPANS)
                .query((rs, n) -> {
                    Instant at = rs.getTimestamp("started_at").toInstant();
                    double offsetUs = (at.getEpochSecond() - start.getEpochSecond()) * 1_000_000.0
                            + (at.getNano() - start.getNano()) / 1000.0;
                    return new Span(rs.getString("span_id"), rs.getString("parent_id"), rs.getString("name"),
                            offsetUs / 1000.0, rs.getLong("duration_us") / 1000.0, rs.getBoolean("error"),
                            json.readValue(rs.getString("attributes"), ATTRIBUTES));
                })
                .list();
        return Optional.of(new Trace(request.get(), spans));
    }

    /** Model calls of a workspace by model: volume, failures, latency and time to first token. */
    public record ModelStats(String model, long calls, long failed, double p50Ms, double p95Ms, Double firstTokenP95Ms,
            long promptTokens, long completionTokens) {
    }

    public record Stats(Instant since, long requests, long failedRequests, double p95Ms, long llmCalls,
            List<ModelStats> models) {
    }

    public Stats stats(UUID tenantId, Instant since) {
        var totals = jdbc.sql("""
                SELECT count(*) AS requests,
                       count(*) FILTER (WHERE EXISTS (SELECT 1 FROM trace_span c WHERE c.tenant_id = r.tenant_id
                                                     AND c.trace_id = r.trace_id AND c.error)) AS failed,
                       coalesce(percentile_cont(0.95) WITHIN GROUP (ORDER BY r.duration_us), 0) / 1000.0 AS p95
                FROM trace_span r WHERE r.tenant_id = :tenant AND r.is_root AND r.started_at >= :since""")
                .param("tenant", tenantId).param("since", Timestamp.from(since))
                .query((rs, n) -> new Stats(since, rs.getLong("requests"), rs.getLong("failed"), rs.getDouble("p95"), 0,
                        List.of()))
                .single();
        var models = jdbc.sql("""
                SELECT coalesce(attributes->>'llm.model', '?') AS model, count(*) AS calls,
                       count(*) FILTER (WHERE error) AS failed,
                       percentile_cont(0.5) WITHIN GROUP (ORDER BY duration_us) / 1000.0 AS p50,
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY duration_us) / 1000.0 AS p95,
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY (attributes->>'llm.first_token_ms')::double precision)
                           AS ttft,
                       coalesce(sum((attributes->>'llm.prompt_tokens')::bigint), 0) AS prompt,
                       coalesce(sum((attributes->>'llm.completion_tokens')::bigint), 0) AS completion
                FROM trace_span WHERE tenant_id = :tenant AND name = :llm AND started_at >= :since
                GROUP BY 1 ORDER BY calls DESC""")
                .param("tenant", tenantId).param("llm", LLM_CALL).param("since", Timestamp.from(since))
                .query((rs, n) -> new ModelStats(rs.getString("model"), rs.getLong("calls"), rs.getLong("failed"),
                        rs.getDouble("p50"), rs.getDouble("p95"), nullableDouble(rs, "ttft"), rs.getLong("prompt"),
                        rs.getLong("completion")))
                .list();
        return new Stats(since, totals.requests(), totals.failedRequests(), totals.p95Ms(),
                models.stream().mapToLong(ModelStats::calls).sum(), models);
    }

    @Scheduled(cron = "${teambrain.traces.retention-cron:0 45 3 * * *}")
    void purge() {
        int n = jdbc.sql("DELETE FROM trace_span WHERE started_at < ?")
                .param(Timestamp.from(clock.instant().minus(props.retention()))).update();
        if (n > 0) {
            log.info("Deleted {} request spans older than {}", n, props.retention());
        }
    }

    // the request (root span) and what its steps add up to
    private static final String SELECT_REQUESTS = """
            SELECT r.trace_id, r.request_id, r.user_id, r.name, r.started_at, r.duration_us,
                   r.attributes->>'http.method' AS method, r.attributes->>'http.route' AS route,
                   (r.attributes->>'http.status')::int AS status,
                   a.spans, a.any_error, a.llm_calls, a.llm_us, a.prompt_tokens, a.completion_tokens, a.first_token_ms,
                   a.models
            FROM trace_span r
            CROSS JOIN LATERAL (
                SELECT count(*) AS spans, bool_or(c.error) AS any_error,
                       count(*) FILTER (WHERE c.name = 'llm call') AS llm_calls,
                       coalesce(sum(c.duration_us) FILTER (WHERE c.name = 'llm call'), 0) AS llm_us,
                       coalesce(sum((c.attributes->>'llm.prompt_tokens')::bigint), 0) AS prompt_tokens,
                       coalesce(sum((c.attributes->>'llm.completion_tokens')::bigint), 0) AS completion_tokens,
                       min((c.attributes->>'llm.first_token_ms')::bigint) AS first_token_ms,
                       array_remove(array_agg(DISTINCT c.attributes->>'llm.model'), NULL) AS models
                FROM trace_span c WHERE c.tenant_id = r.tenant_id AND c.trace_id = r.trace_id) a""";

    private static Request request(ResultSet rs) throws SQLException {
        var models = new ArrayList<String>();
        var array = rs.getArray("models");
        if (array != null) {
            for (Object m : (Object[]) array.getArray()) {
                models.add((String) m);
            }
        }
        Long firstToken = rs.getObject("first_token_ms") == null ? null : rs.getLong("first_token_ms");
        Integer status = rs.getObject("status") == null ? null : rs.getInt("status");
        return new Request(rs.getString("trace_id"), rs.getString("request_id"), rs.getObject("user_id", UUID.class),
                rs.getString("name"), rs.getString("method"), rs.getString("route"), status,
                rs.getTimestamp("started_at").toInstant(), rs.getLong("duration_us") / 1000, rs.getBoolean("any_error"),
                rs.getInt("spans"), rs.getInt("llm_calls"), rs.getLong("llm_us") / 1000, rs.getLong("prompt_tokens"),
                rs.getLong("completion_tokens"), firstToken, models);
    }

    private static Double nullableDouble(ResultSet rs, String column) throws SQLException {
        double v = rs.getDouble(column);
        return rs.wasNull() ? null : v;
    }
}
