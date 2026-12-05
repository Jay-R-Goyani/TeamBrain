-- Request traces for Admin → Requests: the spans of each user request (search, permission checks,
-- model calls), kept per workspace for a few days. Spans carry ids, counts, sizes, durations and
-- outcomes only: never a question, prompt, answer or document text.

CREATE TABLE trace_span (
    tenant_id   uuid        NOT NULL REFERENCES tenant (id) ON DELETE CASCADE,
    trace_id    text        NOT NULL,
    span_id     text        NOT NULL,
    parent_id   text,
    -- the request itself (no parent in this process): one per trace
    is_root     boolean     NOT NULL,
    user_id     uuid,
    -- the X-Request-Id the user saw (and an error's errorId)
    request_id  text,
    name        text        NOT NULL,
    started_at  timestamptz NOT NULL,
    duration_us bigint      NOT NULL,
    error       boolean     NOT NULL DEFAULT false,
    attributes  jsonb       NOT NULL DEFAULT '{}'::jsonb,
    PRIMARY KEY (tenant_id, trace_id, span_id),
    CONSTRAINT trace_span_user_fk FOREIGN KEY (user_id, tenant_id)
        REFERENCES app_user (id, tenant_id) ON DELETE SET NULL (user_id),
    CONSTRAINT trace_span_ids_ck CHECK (trace_id ~ '^[0-9a-f]{32}$' AND span_id ~ '^[0-9a-f]{16}$'),
    CONSTRAINT trace_span_attributes_ck CHECK (jsonb_typeof(attributes) = 'object')
);

-- the request list: newest requests of a workspace
CREATE INDEX trace_span_requests ON trace_span (tenant_id, started_at DESC) WHERE is_root;
-- a request found by the id its user quotes
CREATE INDEX trace_span_request_id ON trace_span (tenant_id, request_id) WHERE is_root AND request_id IS NOT NULL;
-- retention
CREATE INDEX trace_span_age ON trace_span (started_at);

-- summaries and the agent's model planner are model calls too (they were refused by this check, so
-- their tokens went unrecorded)
ALTER TABLE ai_usage DROP CONSTRAINT ai_usage_feature_ck;
ALTER TABLE ai_usage ADD CONSTRAINT ai_usage_feature_ck CHECK (feature IN ('answer', 'agent', 'summary', 'planner'));
