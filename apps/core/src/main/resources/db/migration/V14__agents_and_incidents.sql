-- M6: incidents join the knowledge graph; agents get tasks, steps and actions that wait for a
-- person's approval before anything runs.

-- An incident is extracted from RCAs, incident tickets and threads; RESOLVED links the people who
-- led or fixed it. Evidence rules are unchanged: a fact is only as visible as its documents.
ALTER TABLE graph_entity DROP CONSTRAINT graph_entity_type_ck;
ALTER TABLE graph_entity ADD CONSTRAINT graph_entity_type_ck CHECK (type IN ('PERSON', 'TEAM', 'PROJECT', 'SERVICE',
    'TECHNOLOGY', 'TOPIC', 'DECISION', 'INCIDENT'));
ALTER TABLE graph_edge DROP CONSTRAINT graph_edge_type_ck;
ALTER TABLE graph_edge ADD CONSTRAINT graph_edge_type_ck CHECK (type IN ('MEMBER_OF', 'WORKED_ON', 'OWNS', 'WORKED_WITH',
    'DISCUSSED', 'MENTIONED', 'USES', 'INVOLVES', 'OWNED_BY', 'MADE', 'AFFECTS', 'RESOLVED'));
-- traversal from either end
CREATE INDEX graph_edge_source_idx ON graph_edge (source_id, type);

-- One agent run: the request, what it decided to do, how it ended. The answer itself is stored
-- as a conversation message (answers), referenced by message_id.
CREATE TABLE agent_task (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid NOT NULL REFERENCES tenant (id),
    user_id         uuid NOT NULL,
    conversation_id uuid,
    message_id      uuid,
    request         text NOT NULL,
    intent          text NOT NULL,
    status          text NOT NULL,
    tool_calls      integer NOT NULL DEFAULT 0,
    -- the concise activity lines shown to the user, in order
    activities      jsonb NOT NULL DEFAULT '[]',
    error           text,
    started_at      timestamptz NOT NULL DEFAULT now(),
    finished_at     timestamptz,
    CONSTRAINT agent_task_id_tenant_uk UNIQUE (id, tenant_id),
    CONSTRAINT agent_task_user_fk FOREIGN KEY (user_id, tenant_id) REFERENCES app_user (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT agent_task_status_ck CHECK (status IN ('running', 'completed', 'failed', 'cancelled')),
    CONSTRAINT agent_task_request_ck CHECK (length(request) <= 2000),
    CONSTRAINT agent_task_error_ck CHECK (length(error) <= 500),
    CONSTRAINT agent_task_activities_ck CHECK (jsonb_typeof(activities) = 'array')
);
CREATE INDEX agent_task_user_idx ON agent_task (tenant_id, user_id, started_at DESC);
CREATE INDEX agent_task_status_idx ON agent_task (tenant_id, status, started_at DESC);

-- Every tool call of a task: the validated input (ids and query terms, never document text), a
-- summary of the output (counts and ids) and how it went.
CREATE TABLE agent_step (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id   uuid NOT NULL,
    task_id     uuid NOT NULL,
    ordinal     integer NOT NULL,
    tool        text NOT NULL,
    activity    text NOT NULL,
    status      text NOT NULL,
    input       jsonb NOT NULL DEFAULT '{}',
    summary     jsonb NOT NULL DEFAULT '{}',
    duration_ms integer,
    error       text,
    created_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT agent_step_task_fk FOREIGN KEY (task_id, tenant_id) REFERENCES agent_task (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT agent_step_uk UNIQUE (task_id, ordinal),
    CONSTRAINT agent_step_status_ck CHECK (status IN ('completed', 'failed', 'cancelled')),
    CONSTRAINT agent_step_error_ck CHECK (length(error) <= 500)
);

-- An action the agent proposed. Nothing runs until a person approves exactly this payload: the
-- approval records the payload hash, and editing the payload puts the action back to awaiting
-- approval. One row moves awaiting_approval -> approved -> executing -> completed (or rejected,
-- cancelled, failed, expired); the status change is a guarded UPDATE, so two approvals can't both
-- execute.
CREATE TABLE agent_action (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       uuid NOT NULL REFERENCES tenant (id),
    task_id         uuid NOT NULL,
    conversation_id uuid,
    message_id      uuid,
    requested_by    uuid NOT NULL,
    type            text NOT NULL,
    target_system   text NOT NULL,
    risk            text NOT NULL,
    title           text NOT NULL,
    reason          text NOT NULL,
    impact          text,
    payload         jsonb NOT NULL,
    payload_hash    text NOT NULL,
    -- the documents the proposal was built from: [{documentId, title}]
    evidence        jsonb NOT NULL DEFAULT '[]',
    status          text NOT NULL,
    approved_by     uuid,
    approved_at     timestamptz,
    approved_hash   text,
    executed_at     timestamptz,
    execution_mode  text,
    result          jsonb,
    error           text,
    expires_at      timestamptz NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT agent_action_task_fk FOREIGN KEY (task_id, tenant_id) REFERENCES agent_task (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT agent_action_requester_fk FOREIGN KEY (requested_by, tenant_id) REFERENCES app_user (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT agent_action_approver_fk FOREIGN KEY (approved_by, tenant_id) REFERENCES app_user (id, tenant_id),
    CONSTRAINT agent_action_status_ck CHECK (status IN ('awaiting_approval', 'approved', 'executing', 'completed', 'rejected',
        'cancelled', 'failed', 'expired')),
    CONSTRAINT agent_action_risk_ck CHECK (risk IN ('low', 'medium', 'high')),
    CONSTRAINT agent_action_mode_ck CHECK (execution_mode IN ('simulated', 'live')),
    CONSTRAINT agent_action_approved_ck CHECK (status IN ('awaiting_approval', 'expired', 'cancelled', 'rejected')
        OR (approved_by IS NOT NULL AND approved_hash = payload_hash)),
    CONSTRAINT agent_action_payload_ck CHECK (jsonb_typeof(payload) = 'object'),
    CONSTRAINT agent_action_error_ck CHECK (length(error) <= 500)
);
CREATE INDEX agent_action_conversation_idx ON agent_action (tenant_id, conversation_id);
CREATE INDEX agent_action_status_idx ON agent_action (tenant_id, status, created_at DESC);
CREATE INDEX agent_action_expiry_idx ON agent_action (expires_at) WHERE status = 'awaiting_approval';
