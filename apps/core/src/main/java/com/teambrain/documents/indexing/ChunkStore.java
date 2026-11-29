package com.teambrain.documents.indexing;

import com.pgvector.PGvector;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes chunks. A document's chunks are always replaced as a whole, in one transaction, and only
 * if the document is still live at that version, so there are never duplicates, leftovers from
 * an older version, or chunks of a deleted document.
 */
@Component
public class ChunkStore {

    private final JdbcClient jdbc;

    ChunkStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record NewChunk(int ordinal, String chunkKey, String heading, String content, int charStart, int charEnd,
            int tokenEstimate) {
    }

    /** Returns false (and writes nothing) if the document moved on or was deleted meanwhile. */
    @Transactional
    public boolean replace(UUID tenantId, UUID documentId, long version, String title, List<NewChunk> chunks) {
        Long current = jdbc.sql("""
                SELECT source_version FROM document WHERE tenant_id = ? AND id = ? AND deleted_at IS NULL FOR UPDATE""")
                .params(tenantId, documentId).query(Long.class).optional().orElse(null);
        if (current == null || current != version) {
            return false;
        }
        // vectors of chunks whose text didn't change are kept (the key covers everything embedded)
        var kept = new HashMap<String, String[]>();
        jdbc.sql("""
                SELECT chunk_key, embedding::text, embedding_model FROM chunk
                WHERE tenant_id = ? AND document_id = ? AND embedding_model IS NOT NULL""")
                .params(tenantId, documentId)
                .query(rs -> {
                    kept.put(rs.getString(1), new String[] {rs.getString(2), rs.getString(3)});
                });
        jdbc.sql("DELETE FROM chunk WHERE tenant_id = ? AND document_id = ?").params(tenantId, documentId).update();
        for (NewChunk c : chunks) {
            String[] vector = kept.getOrDefault(c.chunkKey(), new String[2]);
            jdbc.sql("""
                    INSERT INTO chunk (tenant_id, document_id, document_version, ordinal, chunk_key, heading, content,
                        char_start, char_end, token_estimate, embedding, embedding_model, search_tsv)
                    VALUES (:t, :d, :v, :o, :k, :h, :c, :s, :e, :tok, CAST(:vec AS vector), :model,
                        setweight(to_tsvector('english', coalesce(:title, '')), 'A')
                        || setweight(to_tsvector('english', coalesce(:h, '')), 'B')
                        || to_tsvector('english', :c))""")
                    .param("t", tenantId).param("d", documentId).param("v", version).param("o", c.ordinal())
                    .param("k", c.chunkKey()).param("h", c.heading()).param("c", c.content())
                    .param("s", c.charStart()).param("e", c.charEnd()).param("tok", c.tokenEstimate())
                    .param("vec", vector[0]).param("model", vector[1]).param("title", title)
                    .update();
        }
        // the words this document adds to the company's spelling vocabulary (see DocumentSearch.spellings)
        var text = new StringBuilder(title == null ? "" : title);
        chunks.forEach(c -> text.append(' ').append(c.heading() == null ? "" : c.heading()).append(' ').append(c.content()));
        jdbc.sql("""
                INSERT INTO search_word (tenant_id, word, documents)
                SELECT :t, w.word, 1
                FROM (SELECT DISTINCT word FROM regexp_split_to_table(lower(:text), '[^[:alpha:]]+') AS word) w
                WHERE length(w.word) BETWEEN 4 AND 30
                ON CONFLICT (tenant_id, word) DO UPDATE SET documents = search_word.documents + 1""")
                .param("t", tenantId).param("text", text.toString()).update();
        return true;
    }

    public int delete(UUID tenantId, UUID documentId) {
        return jdbc.sql("DELETE FROM chunk WHERE tenant_id = ? AND document_id = ?").params(tenantId, documentId).update();
    }

    public record PendingEmbedding(UUID chunkId, UUID tenantId, String title, String heading, String content) {
    }

    /**
     * Chunks of live documents without an embedding from {@code model}, oldest first. Chunks this
     * model rejected are skipped.
     */
    public List<PendingEmbedding> needingEmbedding(String model, int limit) {
        return jdbc.sql("""
                SELECT c.id, c.tenant_id, d.title, c.heading, c.content FROM chunk c
                JOIN document d ON d.id = c.document_id AND d.tenant_id = c.tenant_id AND d.deleted_at IS NULL
                WHERE c.embedding_model IS DISTINCT FROM :m AND c.embedding_rejected_by IS DISTINCT FROM :m
                ORDER BY c.created_at LIMIT :limit""")
                .param("m", model).param("limit", limit)
                .query((rs, n) -> new PendingEmbedding(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getString(3), rs.getString(4), rs.getString(5)))
                .list();
    }

    public void setEmbedding(UUID chunkId, float[] vector, String model) {
        jdbc.sql("UPDATE chunk SET embedding = ?, embedding_model = ? WHERE id = ?")
                .params(new PGvector(vector), model, chunkId).update();
    }

    public void rejectEmbedding(UUID chunkId, String model) {
        jdbc.sql("UPDATE chunk SET embedding_rejected_by = ? WHERE id = ?").params(model, chunkId).update();
    }

    /** Dimension of the chunk.embedding column, so a misconfigured model is caught at startup. */
    public int embeddingDimensions() {
        return jdbc.sql("""
                SELECT atttypmod FROM pg_attribute
                WHERE attrelid = 'chunk'::regclass AND attname = 'embedding'""").query(Integer.class).single();
    }

    public record Coverage(long chunks, long embedded, long rejected) {
    }

    public Coverage coverage(UUID tenantId, String model) {
        return jdbc.sql("""
                SELECT count(*), count(*) FILTER (WHERE embedding_model = :m),
                       count(*) FILTER (WHERE embedding_rejected_by = :m)
                FROM chunk WHERE tenant_id = :t""")
                .param("m", model).param("t", tenantId)
                .query((rs, n) -> new Coverage(rs.getLong(1), rs.getLong(2), rs.getLong(3))).single();
    }
}
