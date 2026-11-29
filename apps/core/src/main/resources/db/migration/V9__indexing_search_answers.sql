-- M4: indexing pipeline, search index, conversations and feedback.

-- The M1 chunk table was a placeholder that nothing ever wrote. It's rebuilt with its real shape:
-- the ACL copy is gone (search joins the document, so a permission change is effective at once and
-- the two can't drift), the embedding gets its fixed dimension, and the text index covers title and
-- heading too.
DROP TABLE chunk;

CREATE TABLE chunk (
    id               uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id        uuid NOT NULL,
    document_id      uuid NOT NULL,
    -- the document version this chunk was cut from
    document_version bigint NOT NULL,
    ordinal          integer NOT NULL,
    -- stable id: sha-256 of document id, version, ordinal and text
    chunk_key        text NOT NULL,
    heading          text,
    content          text NOT NULL,
    char_start       integer NOT NULL,
    char_end         integer NOT NULL,
    token_estimate   integer NOT NULL,
    -- 768 = nomic-embed-text (and the deterministic dev embedder). Changing models means a new migration.
    embedding        vector(768),
    embedding_model  text,
    search_tsv       tsvector NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT chunk_document_fk FOREIGN KEY (document_id, tenant_id)
        REFERENCES document (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT chunk_ordinal_uk UNIQUE (document_id, ordinal),
    CONSTRAINT chunk_key_uk UNIQUE (chunk_key),
    CONSTRAINT chunk_ordinal_ck CHECK (ordinal >= 0),
    CONSTRAINT chunk_span_ck CHECK (char_start >= 0 AND char_end >= char_start),
    CONSTRAINT chunk_embedding_model_ck CHECK ((embedding IS NULL) = (embedding_model IS NULL))
);
CREATE INDEX chunk_document_idx ON chunk (document_id);
CREATE INDEX chunk_tenant_idx ON chunk (tenant_id);
CREATE INDEX chunk_tsv_idx ON chunk USING gin (search_tsv);
CREATE INDEX chunk_embedding_idx ON chunk USING hnsw (embedding vector_cosine_ops);
CREATE INDEX chunk_missing_embedding_idx ON chunk (created_at) WHERE embedding IS NULL;

-- One row per document: where it is in the indexing pipeline.
CREATE TABLE document_index (
    document_id     uuid PRIMARY KEY,
    tenant_id       uuid NOT NULL,
    status          text NOT NULL,
    -- newest document version we were told about, and the one the chunks are from
    target_version  bigint NOT NULL,
    indexed_version bigint,
    attempts        integer NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    locked_until    timestamptz,
    last_error      text,
    chunk_count     integer,
    text_length     integer,
    extractor       text,
    queued_at       timestamptz NOT NULL DEFAULT now(),
    started_at      timestamptz,
    indexed_at      timestamptz,
    updated_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT document_index_document_fk FOREIGN KEY (document_id, tenant_id)
        REFERENCES document (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT document_index_status_ck
        CHECK (status IN ('pending', 'processing', 'indexed', 'failed', 'deleted')),
    CONSTRAINT document_index_error_length CHECK (last_error IS NULL OR length(last_error) <= 500)
);
CREATE INDEX document_index_due_idx ON document_index (next_attempt_at) WHERE status IN ('pending', 'processing');
CREATE INDEX document_index_status_idx ON document_index (tenant_id, status);

-- Conversations belong to one user in one tenant.
CREATE TABLE conversation (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  uuid NOT NULL,
    user_id    uuid NOT NULL,
    title      text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT conversation_id_tenant_uk UNIQUE (id, tenant_id),
    CONSTRAINT conversation_user_fk FOREIGN KEY (user_id, tenant_id)
        REFERENCES app_user (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT conversation_title_length CHECK (length(title) <= 200)
);
CREATE INDEX conversation_user_idx ON conversation (tenant_id, user_id, updated_at DESC);

CREATE TABLE conversation_message (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    conversation_id uuid NOT NULL,
    tenant_id       uuid NOT NULL,
    role            text NOT NULL,
    content         text NOT NULL,
    -- assistant messages: answered | insufficient_evidence | error
    status          text,
    -- assistant messages: [{"n":1,"documentId":...,"passage":...,"title":...,"url":...,"source":...,
    -- "section":...,"snippet":...}]; re-checked against permissions on every read
    citations       jsonb NOT NULL DEFAULT '[]',
    model           text,
    latency_ms      integer,
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT message_id_tenant_uk UNIQUE (id, tenant_id),
    CONSTRAINT message_conversation_fk FOREIGN KEY (conversation_id, tenant_id)
        REFERENCES conversation (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT message_role_ck CHECK (role IN ('user', 'assistant')),
    CONSTRAINT message_status_ck CHECK (status IS NULL OR status IN ('answered', 'insufficient_evidence', 'error')),
    CONSTRAINT message_citations_array CHECK (jsonb_typeof(citations) = 'array')
);
CREATE INDEX message_conversation_idx ON conversation_message (conversation_id, created_at);

-- Feedback: a rating and an optional reason code; free text is short and optional.
CREATE TABLE answer_feedback (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  uuid NOT NULL,
    user_id    uuid NOT NULL,
    message_id uuid NOT NULL,
    rating     text NOT NULL,
    reason     text,
    comment    text,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT answer_feedback_message_fk FOREIGN KEY (message_id, tenant_id)
        REFERENCES conversation_message (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT answer_feedback_one_per_user UNIQUE (message_id, user_id),
    CONSTRAINT answer_feedback_rating_ck CHECK (rating IN ('helpful', 'not_helpful')),
    CONSTRAINT answer_feedback_reason_ck CHECK (reason IS NULL OR reason IN
        ('incorrect', 'incomplete', 'wrong_sources', 'not_relevant', 'outdated', 'other')),
    CONSTRAINT answer_feedback_comment_length CHECK (comment IS NULL OR length(comment) <= 500)
);

CREATE TABLE search_feedback (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   uuid NOT NULL REFERENCES tenant (id) ON DELETE CASCADE,
    user_id     uuid NOT NULL,
    -- sha-256 of the normalised query: groups feedback without storing what people searched for
    query_hash  text NOT NULL,
    document_id uuid,
    rating      text NOT NULL,
    reason      text,
    created_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT search_feedback_rating_ck CHECK (rating IN ('helpful', 'not_helpful')),
    CONSTRAINT search_feedback_reason_ck CHECK (reason IS NULL OR reason IN
        ('not_relevant', 'outdated', 'missing_result', 'other'))
);

-- Added to V8 after some databases had already applied it; created here (idempotently) so every
-- database ends up with it. One connector per source type per tenant.
CREATE UNIQUE INDEX IF NOT EXISTS connector_one_per_type ON connector (tenant_id, source_type);
