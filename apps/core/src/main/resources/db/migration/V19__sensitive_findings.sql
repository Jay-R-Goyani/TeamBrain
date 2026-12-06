-- Sensitive-data scans by the sensitive-data worker (workers/sensitive-data): which kinds of secrets
-- and personal data a document's indexed text contains. Types, counts and passage numbers only: the
-- matched values are never sent to core and never stored.

-- One row per scanned document: the version whose indexed text was scanned. A report for an older
-- version than the stored one is ignored, so redelivered or reordered reports can't undo a newer scan.
CREATE TABLE sensitive_scan (
    document_id    uuid        NOT NULL,
    tenant_id      uuid        NOT NULL,
    source_version bigint      NOT NULL,
    -- name/version of the scanner that reported (e.g. sensitive-data/0.1.0)
    scanner        text        NOT NULL,
    scanned_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (document_id, tenant_id),
    CONSTRAINT sensitive_scan_document_fk FOREIGN KEY (document_id, tenant_id)
        REFERENCES document (id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT sensitive_scan_scanner_ck CHECK (length(scanner) BETWEEN 1 AND 100)
);
CREATE INDEX sensitive_scan_tenant_idx ON sensitive_scan (tenant_id, scanned_at DESC);

-- What a scan found, one row per finding type. A clean scan has no rows here.
CREATE TABLE sensitive_finding (
    document_id  uuid    NOT NULL,
    tenant_id    uuid    NOT NULL,
    -- detector name, e.g. aws_access_key_id, credit_card
    finding_type text    NOT NULL,
    category     text    NOT NULL,
    severity     text    NOT NULL,
    -- distinct matched values in the document (passages overlap, so occurrences aren't counted)
    match_count  integer NOT NULL,
    -- ordinals of the passages (chunks) it was found in, first 20
    passages     integer[] NOT NULL,
    in_title     boolean NOT NULL DEFAULT false,
    PRIMARY KEY (document_id, tenant_id, finding_type),
    CONSTRAINT sensitive_finding_scan_fk FOREIGN KEY (document_id, tenant_id)
        REFERENCES sensitive_scan (document_id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT sensitive_finding_type_ck CHECK (finding_type ~ '^[a-z][a-z0-9_]{0,63}$'),
    CONSTRAINT sensitive_finding_category_ck CHECK (category IN ('secret', 'pii')),
    CONSTRAINT sensitive_finding_severity_ck CHECK (severity IN ('high', 'medium', 'low')),
    CONSTRAINT sensitive_finding_count_ck CHECK (match_count > 0),
    CONSTRAINT sensitive_finding_passages_ck CHECK (cardinality(passages) <= 20)
);
CREATE INDEX sensitive_finding_tenant_idx ON sensitive_finding (tenant_id);
