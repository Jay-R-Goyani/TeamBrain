CREATE TABLE connector (
    id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id             uuid NOT NULL REFERENCES tenant (id),
    source_type           text NOT NULL,
    name                  text NOT NULL,
    -- non-secret settings only; credentials go to connector_secret
    config                jsonb NOT NULL DEFAULT '{}',
    enabled               boolean NOT NULL DEFAULT true,
    -- null = use the global default interval
    sync_interval_seconds integer,
    created_at            timestamptz NOT NULL DEFAULT now(),
    updated_at            timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT connector_id_tenant_uk UNIQUE (id, tenant_id),
    CONSTRAINT connector_tenant_name_uk UNIQUE (tenant_id, name),
    CONSTRAINT connector_type_format CHECK (source_type ~ '^[a-z][a-z0-9-]*$'),
    CONSTRAINT connector_config_object CHECK (jsonb_typeof(config) = 'object'),
    -- backstop against credentials ending up in plain config (the API rejects these too)
    CONSTRAINT connector_config_no_secrets CHECK (NOT config ?| ARRAY[
        'password', 'secret', 'token', 'apiKey', 'api_key', 'accessKey', 'secretKey', 'privateKey', 'clientSecret']),
    CONSTRAINT connector_interval_ck CHECK (sync_interval_seconds IS NULL OR sync_interval_seconds >= 60)
);
CREATE INDEX connector_enabled_idx ON connector (enabled) WHERE enabled;

-- Encrypted credentials (AES-256-GCM, done by the application). The key is never stored here;
-- key_id says which configured key encrypted the row so keys can be rotated.
CREATE TABLE connector_secret (
    connector_id uuid NOT NULL,
    tenant_id    uuid NOT NULL,
    name         text NOT NULL,
    algorithm    text NOT NULL DEFAULT 'AES-256-GCM',
    key_id       text NOT NULL,
    nonce        bytea NOT NULL,
    ciphertext   bytea NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (connector_id, name),
    CONSTRAINT connector_secret_connector_fk FOREIGN KEY (connector_id, tenant_id)
        REFERENCES connector (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT connector_secret_nonce_len CHECK (octet_length(nonce) = 12)
);

CREATE TABLE sync_cursor (
    connector_id         uuid PRIMARY KEY,
    tenant_id            uuid NOT NULL,
    -- opaque, connector-defined position; null = start from the beginning
    cursor               text,
    status               text NOT NULL DEFAULT 'idle',
    last_attempt_at      timestamptz,
    last_success_at      timestamptz,
    -- exception type + sanitised message, never credentials
    last_error           text,
    consecutive_failures integer NOT NULL DEFAULT 0,
    -- counters from the most recent run
    last_run_stats       jsonb NOT NULL DEFAULT '{}',
    updated_at           timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT sync_cursor_connector_fk FOREIGN KEY (connector_id, tenant_id)
        REFERENCES connector (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT sync_cursor_status_ck CHECK (status IN ('idle', 'running', 'succeeded', 'failed'))
);
