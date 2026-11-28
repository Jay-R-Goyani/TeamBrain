-- M3: permission resolution, freshness and audit.

-- When the connector last confirmed the permissions of everything it synced: set after a
-- successful reconcile, or after an incremental run for sources whose change feed reports
-- sharing changes. The late permission check treats a document as fresh if this or the
-- document's own acl_observed_at is recent enough.
ALTER TABLE sync_cursor ADD COLUMN permissions_synced_at timestamptz;

-- The visibility filter asks "does the ACL contain any of these principals" (acl ?| array).
-- jsonb_path_ops can't answer ?|, so the document index switches to the default jsonb_ops,
-- which serves both ?| and the @> lookups used so far. Only live, readable rows are indexed.
CREATE INDEX document_acl_visible_idx ON document USING gin (acl)
    WHERE deleted_at IS NULL AND permission_state = 'complete';
DROP INDEX document_acl_idx;
CREATE INDEX chunk_acl_any_idx ON chunk USING gin (acl);
DROP INDEX chunk_acl_idx;

-- title filter of the temporary visibility API (replaced by search in M4)
CREATE INDEX document_tenant_title_idx ON document (tenant_id, title) WHERE deleted_at IS NULL;

-- reverse lookups for "which users are under this source group"
CREATE INDEX source_membership_group_idx ON source_membership (tenant_id, source, group_source_id);
CREATE INDEX source_identity_user_idx ON source_identity (tenant_id, user_id) WHERE user_id IS NOT NULL;

-- Security-relevant changes: identity links and unlinks, user status, permission
-- revocations found at the source, cross-tenant attempts, admin actions. Metadata only,
-- never document content or credentials.
CREATE TABLE audit_event (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id    uuid REFERENCES tenant (id) ON DELETE CASCADE,
    occurred_at  timestamptz NOT NULL DEFAULT now(),
    actor        text NOT NULL,
    action       text NOT NULL,
    subject_type text,
    subject_id   text,
    details      jsonb NOT NULL DEFAULT '{}',
    CONSTRAINT audit_event_action_format CHECK (action ~ '^[a-z][a-z_.]*$'),
    CONSTRAINT audit_event_details_object CHECK (jsonb_typeof(details) = 'object')
);
CREATE INDEX audit_event_tenant_idx ON audit_event (tenant_id, occurred_at DESC);
CREATE INDEX audit_event_subject_idx ON audit_event (subject_type, subject_id);

-- One connector per source type per tenant: source identities, memberships and principals are
-- keyed by type, so two Slack workspaces in one tenant would share (and overwrite) the
-- "workspace" group. The service already refuses it; this makes it impossible.
CREATE UNIQUE INDEX connector_one_per_type ON connector (tenant_id, source_type);
