-- M5: the company knowledge graph. Plain tables: entities, the names they were seen under, typed
-- relationships, and the evidence behind every relationship (ADR 0006). A relationship is only ever
-- shown to someone who can read at least one of its evidence documents, so nothing here carries a
-- permission of its own.

CREATE TABLE graph_entity (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   uuid NOT NULL REFERENCES tenant (id),
    type        text NOT NULL,
    name        text NOT NULL,
    -- normalized name; one entity per tenant, type and key ("project atlas" and "atlas" share one)
    key         text NOT NULL,
    -- people come from the directory, never from text alone
    app_user_id uuid,
    attributes  jsonb NOT NULL DEFAULT '{}',
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT graph_entity_id_tenant_uk UNIQUE (id, tenant_id),
    CONSTRAINT graph_entity_key_uk UNIQUE (tenant_id, type, key),
    CONSTRAINT graph_entity_user_fk FOREIGN KEY (app_user_id, tenant_id)
        REFERENCES app_user (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT graph_entity_type_ck CHECK (type IN ('PERSON', 'TEAM', 'PROJECT', 'SERVICE', 'TECHNOLOGY', 'TOPIC',
        'DECISION')),
    CONSTRAINT graph_entity_person_ck CHECK ((type = 'PERSON') = (app_user_id IS NOT NULL))
);
CREATE INDEX graph_entity_name_idx ON graph_entity (tenant_id, lower(name) text_pattern_ops);

-- every surface form an entity was found under ("Atlas", "#project-atlas"), for search and for
-- auditing why a mention was resolved to it
CREATE TABLE graph_alias (
    tenant_id uuid NOT NULL,
    entity_id uuid NOT NULL,
    alias     text NOT NULL,
    PRIMARY KEY (entity_id, alias),
    CONSTRAINT graph_alias_entity_fk FOREIGN KEY (entity_id, tenant_id)
        REFERENCES graph_entity (id, tenant_id) ON DELETE CASCADE
);
CREATE INDEX graph_alias_lookup_idx ON graph_alias (tenant_id, alias text_pattern_ops);

CREATE TABLE graph_edge (
    id         uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id  uuid NOT NULL,
    source_id  uuid NOT NULL,
    type       text NOT NULL,
    target_id  uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT graph_edge_id_tenant_uk UNIQUE (id, tenant_id),
    CONSTRAINT graph_edge_uk UNIQUE (tenant_id, source_id, type, target_id),
    CONSTRAINT graph_edge_source_fk FOREIGN KEY (source_id, tenant_id)
        REFERENCES graph_entity (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT graph_edge_target_fk FOREIGN KEY (target_id, tenant_id)
        REFERENCES graph_entity (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT graph_edge_type_ck CHECK (type IN ('MEMBER_OF', 'WORKED_ON', 'OWNS', 'WORKED_WITH', 'DISCUSSED',
        'MENTIONED', 'USES', 'INVOLVES', 'OWNED_BY', 'MADE', 'AFFECTS')),
    CONSTRAINT graph_edge_no_loop_ck CHECK (source_id <> target_id)
);
CREATE INDEX graph_edge_target_idx ON graph_edge (target_id, type);

CREATE TABLE graph_evidence (
    id                bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id         uuid NOT NULL,
    edge_id           uuid NOT NULL,
    -- null only for the identity directory (team membership)
    document_id       uuid,
    -- the chunk ordinal the evidence was found in (stable across re-indexing, unlike chunk ids)
    passage           integer,
    kind              text NOT NULL,
    snippet           text,
    weight            real NOT NULL,
    observed_at       timestamptz,
    extractor_version text NOT NULL,
    created_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT graph_evidence_edge_fk FOREIGN KEY (edge_id, tenant_id)
        REFERENCES graph_edge (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT graph_evidence_document_fk FOREIGN KEY (document_id, tenant_id)
        REFERENCES document (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT graph_evidence_kind_ck CHECK (kind IN ('directory', 'owner', 'assigned', 'authored', 'reported',
        'participated', 'decided', 'described', 'mentioned')),
    CONSTRAINT graph_evidence_source_ck CHECK ((kind = 'directory') = (document_id IS NULL)),
    CONSTRAINT graph_evidence_snippet_ck CHECK (length(snippet) <= 300)
);
CREATE INDEX graph_evidence_edge_idx ON graph_evidence (edge_id);
CREATE INDEX graph_evidence_document_idx ON graph_evidence (document_id);

-- where each document is in graph processing (the indexing queue's counterpart)
CREATE TABLE graph_document_state (
    document_id       uuid PRIMARY KEY,
    tenant_id         uuid NOT NULL,
    processed_version bigint NOT NULL,
    status            text NOT NULL,
    extractor_version text NOT NULL,
    attempts          integer NOT NULL DEFAULT 0,
    next_attempt_at   timestamptz NOT NULL DEFAULT now(),
    last_error        text,
    -- name-only or ambiguous person mentions left unresolved (diagnostics)
    unresolved        integer NOT NULL DEFAULT 0,
    processed_at      timestamptz,
    updated_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT graph_state_document_fk FOREIGN KEY (document_id, tenant_id)
        REFERENCES document (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT graph_state_status_ck CHECK (status IN ('processed', 'failed', 'deleted')),
    CONSTRAINT graph_state_error_ck CHECK (length(last_error) <= 500)
);
CREATE INDEX graph_state_tenant_idx ON graph_document_state (tenant_id, status);

-- People an answer named (Expert Finder results), kept so a reopened conversation shows them; their
-- evidence documents join evidence_document_ids, so the answer hides if any of them is revoked.
ALTER TABLE conversation_message ADD COLUMN experts jsonb NOT NULL DEFAULT '[]';
