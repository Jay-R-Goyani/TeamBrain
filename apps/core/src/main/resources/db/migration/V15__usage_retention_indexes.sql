-- Release hardening: AI usage accounting, indexes for queries that scanned, and foreign keys that
-- let rows outlive their user.

-- One row per model call (answers and agent answers): what it cost, never what was asked.
CREATE TABLE ai_usage (
    id                uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id         uuid NOT NULL REFERENCES tenant (id) ON DELETE CASCADE,
    user_id           uuid,
    feature           text NOT NULL,
    model             text NOT NULL,
    prompt_tokens     integer NOT NULL,
    completion_tokens integer NOT NULL,
    -- the provider didn't report counts; estimated from characters (about four per token)
    estimated         boolean NOT NULL DEFAULT false,
    latency_ms        integer,
    occurred_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ai_usage_user_fk FOREIGN KEY (user_id, tenant_id)
        REFERENCES app_user (id, tenant_id) ON DELETE SET NULL (user_id),
    CONSTRAINT ai_usage_feature_ck CHECK (feature IN ('answer', 'agent')),
    CONSTRAINT ai_usage_tokens_ck CHECK (prompt_tokens >= 0 AND completion_tokens >= 0)
);
CREATE INDEX ai_usage_tenant_idx ON ai_usage (tenant_id, occurred_at DESC);
CREATE INDEX ai_usage_user_idx ON ai_usage (tenant_id, user_id, occurred_at DESC);
CREATE INDEX ai_usage_occurred_idx ON ai_usage (occurred_at);

-- queries that had no fitting index
CREATE INDEX agent_action_task_idx ON agent_action (tenant_id, task_id);
CREATE INDEX agent_action_requester_idx ON agent_action (tenant_id, requested_by, status);
CREATE INDEX sync_run_tenant_status_idx ON sync_run (tenant_id, status, started_at DESC);
CREATE INDEX graph_entity_user_idx ON graph_entity (tenant_id, app_user_id) WHERE app_user_id IS NOT NULL;
-- retention purges
CREATE INDEX conversation_updated_idx ON conversation (updated_at);
CREATE INDEX agent_task_started_idx ON agent_task (started_at);
CREATE INDEX audit_event_occurred_idx ON audit_event (occurred_at);

-- feedback outlived the user who gave it (and the document it was about)
DELETE FROM answer_feedback f WHERE NOT EXISTS
    (SELECT 1 FROM app_user u WHERE u.id = f.user_id AND u.tenant_id = f.tenant_id);
ALTER TABLE answer_feedback ADD CONSTRAINT answer_feedback_user_fk FOREIGN KEY (user_id, tenant_id)
    REFERENCES app_user (id, tenant_id) ON DELETE CASCADE;
DELETE FROM search_feedback f WHERE NOT EXISTS
    (SELECT 1 FROM app_user u WHERE u.id = f.user_id AND u.tenant_id = f.tenant_id);
ALTER TABLE search_feedback ADD CONSTRAINT search_feedback_user_fk FOREIGN KEY (user_id, tenant_id)
    REFERENCES app_user (id, tenant_id) ON DELETE CASCADE;
UPDATE search_feedback f SET document_id = NULL WHERE document_id IS NOT NULL AND NOT EXISTS
    (SELECT 1 FROM document d WHERE d.id = f.document_id AND d.tenant_id = f.tenant_id);
ALTER TABLE search_feedback ADD CONSTRAINT search_feedback_document_fk FOREIGN KEY (document_id, tenant_id)
    REFERENCES document (id, tenant_id) ON DELETE SET NULL (document_id);
