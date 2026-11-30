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

/**
 * {@code agent_action}. Status changes are guarded updates ({@code WHERE status = ...}): the caller
 * learns from the row count whether it won, so the same action can never be executed twice.
 */
@Repository
public class ActionRepository {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    ActionRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record EvidenceRef(UUID documentId, String title) {
    }

    public record Action(UUID id, UUID tenantId, UUID taskId, UUID conversationId, UUID messageId, UUID requestedBy, String type,
            String targetSystem, String risk, String title, String reason, String impact, Map<String, Object> payload,
            String payloadHash, List<EvidenceRef> evidence, String status, UUID approvedBy, Instant approvedAt, String approvedHash,
            Instant executedAt, String executionMode, Map<String, Object> result, String error, Instant expiresAt,
            Instant createdAt, Instant updatedAt) {
    }

    public UUID create(UUID tenantId, UUID taskId, UUID conversationId, UUID messageId, UUID requestedBy, Payloads.ActionType type,
            String title, String reason, String impact, Map<String, Object> payload, String hash, List<EvidenceRef> evidence,
            Instant expiresAt) {
        return jdbc.sql("""
                INSERT INTO agent_action (tenant_id, task_id, conversation_id, message_id, requested_by, type, target_system, risk,
                    title, reason, impact, payload, payload_hash, evidence, status, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?::jsonb, 'awaiting_approval', ?) RETURNING id""")
                .params(tenantId, taskId, conversationId, messageId, requestedBy, type.type(), type.targetSystem(), type.risk(),
                        title, reason, impact, json.writeValueAsString(payload), hash, json.writeValueAsString(evidence),
                        Timestamp.from(expiresAt))
                .query(UUID.class).single();
    }

    public Optional<Action> find(UUID tenantId, UUID id) {
        return jdbc.sql("SELECT * FROM agent_action WHERE tenant_id = ? AND id = ?").params(tenantId, id).query(this::action)
                .optional();
    }

    public List<Action> byConversation(UUID tenantId, UUID userId, UUID conversationId) {
        return jdbc.sql("""
                SELECT * FROM agent_action WHERE tenant_id = ? AND requested_by = ? AND conversation_id = ? ORDER BY created_at""")
                .params(tenantId, userId, conversationId).query(this::action).list();
    }

    public List<Action> byTask(UUID tenantId, UUID taskId) {
        return jdbc.sql("SELECT * FROM agent_action WHERE tenant_id = ? AND task_id = ? ORDER BY created_at")
                .params(tenantId, taskId).query(this::action).list();
    }

    /** The requester's actions waiting for them, newest first. */
    public List<Action> pending(UUID tenantId, UUID userId, int limit) {
        return jdbc.sql("""
                SELECT * FROM agent_action WHERE tenant_id = ? AND requested_by = ? AND status = 'awaiting_approval'
                ORDER BY created_at DESC LIMIT ?""").params(tenantId, userId, limit).query(this::action).list();
    }

    /** A new payload while still awaiting approval: the hash changes, so any approval in flight misses. */
    public boolean editPayload(UUID tenantId, UUID id, Map<String, Object> payload, String hash) {
        return jdbc.sql("""
                UPDATE agent_action SET payload = ?::jsonb, payload_hash = ?, updated_at = now()
                WHERE tenant_id = ? AND id = ? AND status = 'awaiting_approval'""")
                .params(json.writeValueAsString(payload), hash, tenantId, id).update() == 1;
    }

    /** Claims the approval: only for the exact payload the approver saw, only once. */
    public boolean approve(UUID tenantId, UUID id, UUID approver, String hash) {
        return jdbc.sql("""
                UPDATE agent_action SET status = 'approved', approved_by = ?, approved_at = now(), approved_hash = ?, updated_at = now()
                WHERE tenant_id = ? AND id = ? AND status = 'awaiting_approval' AND payload_hash = ? AND expires_at > now()""")
                .params(approver, hash, tenantId, id, hash).update() == 1;
    }

    public boolean executing(UUID tenantId, UUID id) {
        return jdbc.sql("UPDATE agent_action SET status = 'executing', updated_at = now() WHERE tenant_id = ? AND id = ? AND status = 'approved'")
                .params(tenantId, id).update() == 1;
    }

    public void completed(UUID tenantId, UUID id, String mode, Map<String, Object> result) {
        jdbc.sql("""
                UPDATE agent_action SET status = 'completed', execution_mode = ?, result = ?::jsonb, executed_at = now(), updated_at = now()
                WHERE tenant_id = ? AND id = ? AND status = 'executing'""")
                .params(mode, json.writeValueAsString(result), tenantId, id).update();
    }

    public void failed(UUID tenantId, UUID id, String mode, String error) {
        jdbc.sql("""
                UPDATE agent_action SET status = 'failed', execution_mode = ?, error = ?, executed_at = now(), updated_at = now()
                WHERE tenant_id = ? AND id = ? AND status = 'executing'""")
                .params(mode, AgentRepository.clip(error), tenantId, id).update();
    }

    /**
     * Approved or executing for longer than any execution may take: the instance running it stopped.
     * Marked failed with an error that says the outcome is unknown (simulated actions did nothing).
     */
    public List<UUID> failStuck(java.time.Duration olderThan) {
        return jdbc.sql("""
                UPDATE agent_action SET status = 'failed', executed_at = now(), updated_at = now(),
                    error = 'interrupted: TeamBrain stopped while this action was being executed'
                WHERE status IN ('approved', 'executing') AND updated_at < now() - make_interval(secs => ?)
                RETURNING tenant_id""")
                .param((double) olderThan.toSeconds()).query(UUID.class).list();
    }

    /** rejected or cancelled, from awaiting approval only. */
    public boolean close(UUID tenantId, UUID id, String status, String error) {
        return jdbc.sql("""
                UPDATE agent_action SET status = ?, error = ?, updated_at = now()
                WHERE tenant_id = ? AND id = ? AND status = 'awaiting_approval'""")
                .params(status, AgentRepository.clip(error), tenantId, id).update() == 1;
    }

    public List<UUID> expire() {
        return jdbc.sql("""
                UPDATE agent_action SET status = 'expired', updated_at = now()
                WHERE status = 'awaiting_approval' AND expires_at <= now() RETURNING tenant_id""")
                .query(UUID.class).list();
    }

    public Map<String, Long> countByStatus(UUID tenantId) {
        var out = new java.util.TreeMap<String, Long>();
        jdbc.sql("SELECT status, count(*) FROM agent_action WHERE tenant_id = ? GROUP BY status").param(tenantId).query(rs -> {
            out.put(rs.getString(1), rs.getLong(2));
        });
        return out;
    }

    private Action action(ResultSet rs, int n) throws SQLException {
        return new Action(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class), rs.getObject("task_id", UUID.class),
                rs.getObject("conversation_id", UUID.class), rs.getObject("message_id", UUID.class),
                rs.getObject("requested_by", UUID.class), rs.getString("type"), rs.getString("target_system"), rs.getString("risk"),
                rs.getString("title"), rs.getString("reason"), rs.getString("impact"),
                json.readValue(rs.getString("payload"), new TypeReference<Map<String, Object>>() { }), rs.getString("payload_hash"),
                json.readValue(rs.getString("evidence"), new TypeReference<List<EvidenceRef>>() { }), rs.getString("status"),
                rs.getObject("approved_by", UUID.class), at(rs, "approved_at"), rs.getString("approved_hash"), at(rs, "executed_at"),
                rs.getString("execution_mode"),
                rs.getString("result") == null ? null : json.readValue(rs.getString("result"), new TypeReference<Map<String, Object>>() { }),
                rs.getString("error"), at(rs, "expires_at"), at(rs, "created_at"), at(rs, "updated_at"));
    }

    private static Instant at(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }
}
