-- Several connectors of one type per workspace (two Jira sites, two Slack workspaces): each connector
-- gets its own source key, used as document.source and in its principals (i:/s:<tenant>:<source key>:...).
-- The first connector of a type keeps the type as its key, so existing documents and ACLs are unchanged;
-- later ones are <type>.<name>, e.g. jira.eu.
ALTER TABLE connector DROP CONSTRAINT IF EXISTS connector_one_per_type;
DROP INDEX IF EXISTS connector_one_per_type;
ALTER TABLE connector ADD COLUMN source_key text;

UPDATE connector c SET source_key = CASE WHEN n.rn = 1 THEN c.source_type ELSE c.source_type || '.' || n.rn END
FROM (SELECT id, row_number() OVER (PARTITION BY tenant_id, source_type ORDER BY created_at, id) AS rn FROM connector) n
WHERE n.id = c.id;

ALTER TABLE connector ALTER COLUMN source_key SET NOT NULL;
ALTER TABLE connector ADD CONSTRAINT connector_source_key_format
    CHECK (source_key ~ '^[a-z][a-z0-9-]*(\.[a-z0-9][a-z0-9-]{0,30})?$');
ALTER TABLE connector ADD CONSTRAINT connector_source_key_type
    CHECK (source_key = source_type OR source_key LIKE source_type || '.%');
ALTER TABLE connector ADD CONSTRAINT connector_tenant_source_key_uk UNIQUE (tenant_id, source_key);

-- rows inserted without a key (scripts, older code) get the type, as before
CREATE FUNCTION connector_default_source_key() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.source_key IS NULL THEN
        NEW.source_key := NEW.source_type;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER connector_default_source_key BEFORE INSERT ON connector
    FOR EACH ROW EXECUTE FUNCTION connector_default_source_key();
