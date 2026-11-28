CREATE TABLE document (
    id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id         uuid NOT NULL REFERENCES tenant (id),
    -- connector that last wrote the row (null if it was deleted later)
    connector_id      uuid REFERENCES connector (id) ON DELETE SET NULL,
    source            text NOT NULL,
    external_id       text NOT NULL,
    -- monotonically increasing per document; a write with a version <= this is ignored
    source_version    bigint NOT NULL,
    content_hash      text,
    title             text,
    url               text,
    doc_type          text,
    metadata          jsonb NOT NULL DEFAULT '{}',
    -- array of principal strings, e.g. ["t:acme:all"] or ["g:acme:hr", "u:acme:a@acme.in"].
    -- An empty array means nobody can read it.
    acl               jsonb NOT NULL,
    object_key        text,
    content_type      text,
    content_length    bigint,
    source_updated_at timestamptz,
    deleted_at        timestamptz,
    created_at        timestamptz NOT NULL DEFAULT now(),
    updated_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT document_id_tenant_uk UNIQUE (id, tenant_id),
    CONSTRAINT document_identity_uk UNIQUE (tenant_id, source, external_id),
    CONSTRAINT document_acl_array CHECK (jsonb_typeof(acl) = 'array'),
    CONSTRAINT document_metadata_object CHECK (jsonb_typeof(metadata) = 'object'),
    CONSTRAINT document_version_ck CHECK (source_version >= 0),
    -- live documents must point at their content
    CONSTRAINT document_live_has_content CHECK (deleted_at IS NOT NULL OR (object_key IS NOT NULL AND content_hash IS NOT NULL))
);
CREATE INDEX document_tenant_live_idx ON document (tenant_id, source) WHERE deleted_at IS NULL;
CREATE INDEX document_acl_idx ON document USING gin (acl jsonb_path_ops);
CREATE INDEX document_connector_idx ON document (connector_id);

-- Filled by the indexing milestone; intentionally empty in M1.
CREATE TABLE chunk (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   uuid NOT NULL,
    document_id uuid NOT NULL,
    ordinal     integer NOT NULL,
    content     text NOT NULL,
    metadata    jsonb NOT NULL DEFAULT '{}',
    -- copied from the document so retrieval can filter without a join
    acl         jsonb NOT NULL,
    -- dimension is fixed once an embedding model is chosen; vector indexes come with it
    embedding   vector,
    content_tsv tsvector GENERATED ALWAYS AS (to_tsvector('english', content)) STORED,
    created_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT chunk_document_fk FOREIGN KEY (document_id, tenant_id)
        REFERENCES document (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT chunk_ordinal_uk UNIQUE (document_id, ordinal),
    CONSTRAINT chunk_ordinal_ck CHECK (ordinal >= 0),
    CONSTRAINT chunk_acl_array CHECK (jsonb_typeof(acl) = 'array')
);
CREATE INDEX chunk_tenant_idx ON chunk (tenant_id);
CREATE INDEX chunk_tsv_idx ON chunk USING gin (content_tsv);
CREATE INDEX chunk_acl_idx ON chunk USING gin (acl jsonb_path_ops);
