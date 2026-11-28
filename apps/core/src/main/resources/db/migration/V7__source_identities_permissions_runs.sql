-- M2: identities from source systems, permission state on documents, reconciliation,
-- sync history, webhook events and OAuth state.

-- Users and groups as each source knows them. ACL principals i:/s: point at these rows'
-- (source, source_id), so mapping an identity to a TeamBrain user never rewrites documents.
CREATE TABLE source_identity (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid NOT NULL REFERENCES tenant (id),
    source          text NOT NULL,
    kind            text NOT NULL,
    source_id       text NOT NULL,
    email           text,
    -- only verified emails are used for automatic mapping
    email_verified  boolean NOT NULL DEFAULT false,
    display_name    text,
    status          text NOT NULL DEFAULT 'active',
    -- TeamBrain user this identity belongs to (users only)
    user_id         uuid,
    mapping_method  text,
    -- set by an admin; automatic mapping never changes a locked mapping
    mapping_locked  boolean NOT NULL DEFAULT false,
    -- groups: true once the member list has been read from the source
    members_synced  boolean NOT NULL DEFAULT false,
    attributes      jsonb NOT NULL DEFAULT '{}',
    last_seen_run   uuid,
    last_synced_at  timestamptz NOT NULL DEFAULT now(),
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT source_identity_key_uk UNIQUE (tenant_id, source, kind, source_id),
    CONSTRAINT source_identity_kind_ck CHECK (kind IN ('user', 'group')),
    CONSTRAINT source_identity_status_ck CHECK (status IN ('active', 'inactive', 'deleted')),
    CONSTRAINT source_identity_method_ck CHECK (mapping_method IS NULL
        OR mapping_method IN ('source_id', 'verified_email', 'manual')),
    CONSTRAINT source_identity_user_only CHECK (user_id IS NULL OR kind = 'user'),
    CONSTRAINT source_identity_user_fk FOREIGN KEY (user_id, tenant_id)
        REFERENCES app_user (id, tenant_id) ON DELETE SET NULL (user_id)
);
-- one identity per user per source: two accounts can't both map to the same person
CREATE UNIQUE INDEX source_identity_one_per_user ON source_identity (tenant_id, source, user_id)
    WHERE user_id IS NOT NULL AND status <> 'deleted';
CREATE INDEX source_identity_email_idx ON source_identity (tenant_id, lower(email)) WHERE email IS NOT NULL;

-- Membership as the source reports it (group -> user or group). Full member list per group
-- is replaced on every read, so removals propagate.
CREATE TABLE source_membership (
    tenant_id        uuid NOT NULL REFERENCES tenant (id),
    source           text NOT NULL,
    group_source_id  text NOT NULL,
    member_kind      text NOT NULL,
    member_source_id text NOT NULL,
    synced_at        timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, source, group_source_id, member_kind, member_source_id),
    CONSTRAINT source_membership_kind_ck CHECK (member_kind IN ('user', 'group'))
);
CREATE INDEX source_membership_member_idx ON source_membership (tenant_id, source, member_kind, member_source_id);

-- Permission state: 'incomplete' documents are stored with an empty ACL (nobody) until the
-- source's permissions can be read reliably.
ALTER TABLE document
    ADD COLUMN permission_state text NOT NULL DEFAULT 'complete',
    ADD COLUMN permission_note  text,
    -- when the ACL was observed; ACL-only changes are applied if newer even when the content
    -- version didn't change (e.g. a Confluence restriction edit)
    ADD COLUMN acl_observed_at  timestamptz,
    ADD COLUMN last_seen_run    uuid,
    ADD CONSTRAINT document_permission_state_ck CHECK (permission_state IN ('complete', 'incomplete')),
    ADD CONSTRAINT document_incomplete_is_closed CHECK (permission_state = 'complete' OR acl = '[]'::jsonb);
CREATE INDEX document_quarantined_idx ON document (tenant_id, source) WHERE permission_state = 'incomplete';
CREATE INDEX document_seen_idx ON document (tenant_id, source, last_seen_run);

ALTER TABLE connector
    ADD COLUMN reconcile_interval_seconds integer,
    ADD COLUMN auth_state text NOT NULL DEFAULT 'not_required',
    ADD CONSTRAINT connector_reconcile_interval_ck CHECK (reconcile_interval_seconds IS NULL OR reconcile_interval_seconds >= 300),
    ADD CONSTRAINT connector_auth_state_ck CHECK (auth_state IN ('not_required', 'pending', 'authorized', 'reauthorization_required'));

ALTER TABLE sync_cursor
    ADD COLUMN reconcile_cursor text,
    ADD COLUMN reconcile_run_id uuid,
    ADD COLUMN last_reconcile_at timestamptz,
    ADD COLUMN last_reconcile_success_at timestamptz;

CREATE TABLE sync_run (
    id           uuid PRIMARY KEY,
    connector_id uuid NOT NULL,
    tenant_id    uuid NOT NULL,
    mode         text NOT NULL,
    trigger      text NOT NULL,
    status       text NOT NULL DEFAULT 'running',
    started_at   timestamptz NOT NULL DEFAULT now(),
    finished_at  timestamptz,
    stats        jsonb NOT NULL DEFAULT '{}',
    error        text,
    CONSTRAINT sync_run_connector_fk FOREIGN KEY (connector_id, tenant_id)
        REFERENCES connector (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT sync_run_mode_ck CHECK (mode IN ('incremental', 'reconcile')),
    CONSTRAINT sync_run_status_ck CHECK (status IN ('running', 'succeeded', 'failed'))
);
CREATE INDEX sync_run_connector_idx ON sync_run (connector_id, started_at DESC);

-- Webhook deliveries: dedupe key, what it pointed at, and whether a sync has handled it.
-- Payloads aren't stored (they can contain message text); only ids and the event type.
CREATE TABLE webhook_event (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    connector_id uuid NOT NULL,
    tenant_id    uuid NOT NULL,
    event_key    text NOT NULL,
    event_type   text NOT NULL,
    hints        jsonb NOT NULL DEFAULT '[]',
    received_at  timestamptz NOT NULL DEFAULT now(),
    processed_at timestamptz,
    CONSTRAINT webhook_event_connector_fk FOREIGN KEY (connector_id, tenant_id)
        REFERENCES connector (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT webhook_event_dedupe_uk UNIQUE (connector_id, event_key)
);
CREATE INDEX webhook_event_pending_idx ON webhook_event (connector_id) WHERE processed_at IS NULL;

-- OAuth authorization requests in flight: single use, short-lived. Only a hash of the state
-- value is stored.
CREATE TABLE oauth_state (
    state_hash   text PRIMARY KEY,
    connector_id uuid NOT NULL,
    tenant_id    uuid NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    expires_at   timestamptz NOT NULL,
    CONSTRAINT oauth_state_connector_fk FOREIGN KEY (connector_id, tenant_id)
        REFERENCES connector (id, tenant_id) ON DELETE CASCADE
);
