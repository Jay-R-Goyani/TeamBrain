package com.teambrain.answers.internal;

import com.teambrain.answers.Citation;
import com.teambrain.graph.ExpertFinder.Expert;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Conversations and messages. Every lookup is by tenant + owner: there is no other way in. */
@Repository
public class ConversationRepository {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    ConversationRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Conversation(UUID id, String title, Instant createdAt, Instant updatedAt) {
    }

    public record Message(UUID id, String role, String content, String status, List<Citation> citations, String model,
            Integer latencyMs, Instant createdAt, List<UUID> evidence, List<Expert> experts) {
    }

    public UUID create(UUID tenantId, UUID userId, String title) {
        return jdbc.sql("INSERT INTO conversation (tenant_id, user_id, title) VALUES (?, ?, ?) RETURNING id")
                .params(tenantId, userId, title.length() > 200 ? title.substring(0, 197) + "..." : title)
                .query(UUID.class).single();
    }

    public Optional<Conversation> find(UUID tenantId, UUID userId, UUID id) {
        return jdbc.sql("""
                SELECT id, title, created_at, updated_at FROM conversation
                WHERE tenant_id = ? AND user_id = ? AND id = ?""").params(tenantId, userId, id)
                .query((rs, n) -> new Conversation(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant()))
                .optional();
    }

    public List<Conversation> list(UUID tenantId, UUID userId, int limit) {
        return jdbc.sql("""
                SELECT id, title, created_at, updated_at FROM conversation WHERE tenant_id = ? AND user_id = ?
                ORDER BY updated_at DESC LIMIT ?""").params(tenantId, userId, limit)
                .query((rs, n) -> new Conversation(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant()))
                .list();
    }

    /** Messages of a conversation the user owns (empty otherwise). */
    public List<Message> messages(UUID tenantId, UUID userId, UUID conversationId) {
        return jdbc.sql("""
                SELECT m.id, m.role, m.content, m.status, m.citations::text, m.model, m.latency_ms, m.created_at,
                       m.evidence_document_ids, m.experts::text
                FROM conversation_message m JOIN conversation c ON c.id = m.conversation_id AND c.tenant_id = m.tenant_id
                WHERE c.tenant_id = ? AND c.user_id = ? AND c.id = ? ORDER BY m.created_at, m.role DESC""")
                .params(tenantId, userId, conversationId)
                .query((rs, n) -> message(rs))
                .list();
    }

    /** One assistant message, if it's in a conversation the user owns. */
    public Optional<Message> message(UUID tenantId, UUID userId, UUID messageId) {
        return jdbc.sql("""
                SELECT m.id, m.role, m.content, m.status, m.citations::text, m.model, m.latency_ms, m.created_at,
                       m.evidence_document_ids, m.experts::text
                FROM conversation_message m JOIN conversation c ON c.id = m.conversation_id AND c.tenant_id = m.tenant_id
                WHERE c.tenant_id = ? AND c.user_id = ? AND m.id = ?""")
                .params(tenantId, userId, messageId)
                .query((rs, n) -> message(rs))
                .optional();
    }

    private Message message(ResultSet rs) throws SQLException {
        Array evidence = rs.getArray(9);
        var ids = evidence == null ? List.<UUID>of() : List.of((UUID[]) evidence.getArray());
        return new Message(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                json.readValue(rs.getString(5), new TypeReference<List<Citation>>() { }), rs.getString(6),
                (Integer) rs.getObject(7), rs.getTimestamp(8).toInstant(), ids,
                json.readValue(rs.getString(10), new TypeReference<List<Expert>>() { }));
    }

    public UUID addMessage(UUID tenantId, UUID conversationId, String role, String content, String status,
            List<Citation> citations, List<UUID> evidence, List<Expert> experts, String model, Integer latencyMs, Instant at) {
        UUID id = jdbc.sql("""
                INSERT INTO conversation_message (conversation_id, tenant_id, role, content, status, citations, model,
                    latency_ms, created_at, evidence_document_ids, experts)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?::jsonb) RETURNING id""")
                .params(conversationId, tenantId, role, content, status, json.writeValueAsString(citations), model,
                        latencyMs, Timestamp.from(at), evidence.toArray(UUID[]::new), json.writeValueAsString(experts))
                .query(UUID.class).single();
        jdbc.sql("UPDATE conversation SET updated_at = now() WHERE id = ? AND tenant_id = ?")
                .params(conversationId, tenantId).update();
        return id;
    }

    // renaming doesn't move a conversation up the list, so updated_at stays
    public Optional<Conversation> rename(UUID tenantId, UUID userId, UUID id, String title) {
        int n = jdbc.sql("UPDATE conversation SET title = ? WHERE tenant_id = ? AND user_id = ? AND id = ?")
                .params(title, tenantId, userId, id).update();
        return n == 1 ? find(tenantId, userId, id) : Optional.empty();
    }

    public boolean delete(UUID tenantId, UUID userId, UUID id) {
        return jdbc.sql("DELETE FROM conversation WHERE tenant_id = ? AND user_id = ? AND id = ?")
                .params(tenantId, userId, id).update() == 1;
    }

    public int purgeOlderThan(Instant cutoff) {
        return jdbc.sql("DELETE FROM conversation WHERE updated_at < ?").param(Timestamp.from(cutoff)).update();
    }

    public void feedback(UUID tenantId, UUID userId, UUID messageId, String rating, String reason, String comment) {
        jdbc.sql("""
                INSERT INTO answer_feedback (tenant_id, user_id, message_id, rating, reason, comment)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (message_id, user_id) DO UPDATE SET rating = EXCLUDED.rating, reason = EXCLUDED.reason,
                    comment = EXCLUDED.comment, created_at = now()""")
                .params(tenantId, userId, messageId, rating, reason, comment).update();
    }
}
