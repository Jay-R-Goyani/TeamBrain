package com.teambrain.agents.internal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** {@code agent_task} and {@code agent_step}. Every lookup is by tenant and owner. */
@Repository
public class AgentRepository {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    AgentRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Activity(String text, String status) {
    }

    public record Task(UUID id, UUID tenantId, UUID userId, UUID conversationId, UUID messageId, String request, String intent,
            String status, int toolCalls, List<Activity> activities, String error, Instant startedAt, Instant finishedAt) {
    }

    public record Step(int ordinal, String tool, String activity, String status, Map<String, Object> input,
            Map<String, Object> summary, Integer durationMs, String error) {
    }

    public void create(UUID tenantId, UUID id, UUID userId, UUID conversationId, String request, String intent) {
        jdbc.sql("""
                INSERT INTO agent_task (id, tenant_id, user_id, conversation_id, request, intent, status)
                VALUES (?, ?, ?, ?, ?, ?, 'running')""")
                .params(id, tenantId, userId, conversationId, request, intent).update();
    }

    /** Runs older than the retention: their steps and proposals go with them (cascade). */
    public int purgeOlderThan(java.time.Instant cutoff) {
        return jdbc.sql("DELETE FROM agent_task WHERE started_at < ? AND status <> 'running'")
                .param(java.sql.Timestamp.from(cutoff)).update();
    }

    public void step(UUID tenantId, UUID taskId, Step step) {
        jdbc.sql("""
                INSERT INTO agent_step (tenant_id, task_id, ordinal, tool, activity, status, input, summary, duration_ms, error)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?)""")
                .params(tenantId, taskId, step.ordinal(), step.tool(), step.activity(), step.status(),
                        json.writeValueAsString(step.input()), json.writeValueAsString(step.summary()), step.durationMs(),
                        clip(step.error()))
                .update();
    }

    /** Only a running task can finish; a task already cancelled keeps that status. */
    public boolean finish(UUID tenantId, UUID taskId, String status, UUID conversationId, UUID messageId, int toolCalls,
            List<Activity> activities, String error) {
        return jdbc.sql("""
                UPDATE agent_task SET status = ?, conversation_id = coalesce(?, conversation_id), message_id = ?, tool_calls = ?,
                    activities = ?::jsonb, error = ?, finished_at = now()
                WHERE tenant_id = ? AND id = ? AND status = 'running'""")
                .params(status, conversationId, messageId, toolCalls, json.writeValueAsString(activities), clip(error), tenantId,
                        taskId)
                .update() == 1;
    }

    public boolean cancel(UUID tenantId, UUID userId, UUID taskId) {
        return jdbc.sql("""
                UPDATE agent_task SET status = 'cancelled', finished_at = now()
                WHERE tenant_id = ? AND user_id = ? AND id = ? AND status = 'running'""")
                .params(tenantId, userId, taskId).update() == 1;
    }

    public Optional<Task> find(UUID tenantId, UUID userId, UUID taskId) {
        return jdbc.sql("SELECT * FROM agent_task WHERE tenant_id = ? AND user_id = ? AND id = ?")
                .params(tenantId, userId, taskId).query(this::task).optional();
    }

    public List<Step> steps(UUID tenantId, UUID taskId) {
        return jdbc.sql("SELECT * FROM agent_step WHERE tenant_id = ? AND task_id = ? ORDER BY ordinal")
                .params(tenantId, taskId).query(this::step).list();
    }

    /** Tasks by status since {@code since}, for the workspace admin's view. */
    public Map<String, Long> countByStatus(UUID tenantId, Instant since) {
        var out = new java.util.TreeMap<String, Long>();
        jdbc.sql("SELECT status, count(*) FROM agent_task WHERE tenant_id = ? AND started_at >= ? GROUP BY status")
                .params(tenantId, Timestamp.from(since)).query(rs -> {
                    out.put(rs.getString(1), rs.getLong(2));
                });
        return out;
    }

    /** Running tasks older than {@code before} belong to a crashed or restarted instance: they're marked failed. */
    public int failStale(Instant before) {
        return jdbc.sql("""
                UPDATE agent_task SET status = 'failed', error = 'interrupted by a restart', finished_at = now()
                WHERE status = 'running' AND started_at < ?""").param(Timestamp.from(before)).update();
    }

    private Task task(ResultSet rs, int n) throws SQLException {
        return new Task(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class), rs.getObject("user_id", UUID.class),
                rs.getObject("conversation_id", UUID.class), rs.getObject("message_id", UUID.class), rs.getString("request"),
                rs.getString("intent"), rs.getString("status"), rs.getInt("tool_calls"),
                json.readValue(rs.getString("activities"), new TypeReference<List<Activity>>() { }), rs.getString("error"),
                rs.getTimestamp("started_at").toInstant(),
                rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toInstant());
    }

    private Step step(ResultSet rs, int n) throws SQLException {
        return new Step(rs.getInt("ordinal"), rs.getString("tool"), rs.getString("activity"), rs.getString("status"),
                json.readValue(rs.getString("input"), new TypeReference<Map<String, Object>>() { }),
                json.readValue(rs.getString("summary"), new TypeReference<Map<String, Object>>() { }),
                (Integer) rs.getObject("duration_ms"), rs.getString("error"));
    }

    static String clip(String s) {
        return s == null ? null : s.length() > 500 ? s.substring(0, 497) + "..." : s;
    }
}
