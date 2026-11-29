# Database

PostgreSQL 17 with pgvector. The schema is owned by Flyway; migrations live in
[`apps/core/src/main/resources/db/migration`](../../apps/core/src/main/resources/db/migration)
and run automatically when the core app starts (including `make seed` / `make ingest`).

## Migrations

| Version | File | What it does |
|---------|------|--------------|
| V1 | `V1__extensions.sql` | `CREATE EXTENSION vector` |
| V2 | `V2__identity.sql` | `tenant`, `app_user`, `user_group`, `group_member` |
| V3 | `V3__event_publication.sql` | Spring Modulith event publication registry (outbox) |
| V4 | `V4__connectors.sql` | `connector`, `connector_secret`, `sync_cursor` |
| V5 | `V5__documents.sql` | `document`, `chunk` (empty in M1) |
| V6 | `V6__document_connector_same_tenant.sql` | Makes `document.connector_id` a same-tenant reference (fix found in the M1 audit) |
| V7 | `V7__source_identities_permissions_runs.sql` | M2: `source_identity`, `source_membership`, document `permission_state` / `acl_observed_at` / `last_seen_run`, connector `auth_state` / reconcile interval, reconcile cursor, `sync_run`, `webhook_event`, `oauth_state` |
| V8 | `V8__permissions.sql` | M3: `sync_cursor.permissions_synced_at`; ACL GIN indexes switched to `jsonb_ops` (needed for `?|`), partial on live readable documents; title index; source membership / identity reverse indexes; `audit_event` |
| V9 | `V9__indexing_search_answers.sql` | M4: `chunk` rebuilt (no ACL copy, `vector(768)` + HNSW, weighted `search_tsv`, stable `chunk_key`), `document_index` (pipeline state), `conversation`, `conversation_message`, `answer_feedback`, `search_feedback`; idempotent `connector_one_per_type` |
| V10 | `V10__answer_evidence.sql` | `conversation_message.evidence_document_ids`: every document shown to the model for an answer, re-checked when the answer is shown again |
| V12 | `V12__knowledge_graph.sql` | M5: `graph_entity` (tenant, type, normalized key; people linked to `app_user`), `graph_alias`, `graph_edge` (closed set of types), `graph_evidence` (document, passage, kind, snippet, weight, date, extractor version; cascades with the document), `graph_document_state` (processing per document); `conversation_message.experts` |
| V11 | `V11__embedding_rejections.sql` | `chunk.embedding_rejected_by`: the model that refused to embed a chunk; the embedder skips it until the model changes, so one bad chunk can't block the rest |

Rules:

- Never edit a migration that has been applied anywhere; add a new one (V6 is an example).
- No schema is created by application code. Modulith's own schema initialisation is
  switched off (`spring.modulith.events.jdbc.schema-initialization.enabled=false`).
- `SchemaMigrationTests` checks the applied order, the tables and the constraints below
  against a real Postgres (Testcontainers).

## Tenant model

Every row that belongs to a customer has a `tenant_id`. References between tenant-owned rows
use **composite foreign keys** on `(id, tenant_id)`, so the database itself refuses a link
from one tenant's row to another tenant's row (e.g. adding a user from tenant B to a group in
tenant A, or a document pointing at another tenant's connector). Tests cover these cases.

Uniqueness is per tenant where it should be: the same email, group key, connector name or
document id can exist in two tenants.

## Tables

### `tenant`
`id`, `slug` (unique, `^[a-z0-9][a-z0-9-]{1,62}$`, used in ACL principals), `name`, `status`
(`active`/`suspended`).

### `app_user`
`id`, `tenant_id`, `idp_subject` (the user's id at the identity provider; for Kayzen users this
equals the Keycloak user id, which equals `app_user.id`), `email` (lower-case, unique **per
tenant**, not globally), `display_name`, `status`, `attributes` (jsonb profile data).

### `user_group`
`id`, `tenant_id`, `group_key` (unique per tenant, used in ACL principals), `external_id`,
`name`, `parent_group_id` (same-tenant parent; forms the org tree, e.g. `eng` → `eng-payments`).

### `group_member`
Direct membership edges. Each row has exactly one of `member_user_id` or `member_group_id`
(check constraint), so both user membership and group-in-group nesting (as Google Groups or
Confluence allow) are representable. Indexed for "which groups is this user/group in".

**Effective membership** of a user = their direct groups + every ancestor via
`parent_group_id` + groups reached through `member_group_id` edges, transitively. Computed by
`Users.access` with a recursive CTE (`UNION`, so cycles terminate); see
[permissions.md](permissions.md#effective-principals-principalsofuser).

### `event_publication`
Spring Modulith's registry, copied verbatim from the v2 schema in
`spring-modulith-events-jdbc` 2.1.3. Each `DocumentChanged` event is written here in the same
transaction as the document change, then sent to Kafka; `completion_date` is set once Kafka
acknowledged it. Completed rows are kept (useful for debugging); cleanup is a later task.

### `connector`
`id`, `tenant_id`, `source_type`, `name` (unique per tenant), `config` (jsonb, **non-secret
settings only**), `enabled`, `sync_interval_seconds` (≥ 60, null = default). A check
constraint rejects common credential keys (`password`, `token`, `apiKey`, ...) in `config` as
a backstop; the API rejects them with a clearer message first.

### `connector_secret`
Encrypted credentials, one row per (connector, name): `key_id`, 12-byte `nonce`,
`ciphertext`. AES-256-GCM, done by the app; the key is never stored in the database. See
[connectors.md](connectors.md#secrets).

### `sync_cursor`
One row per connector: opaque `cursor` (connector-defined), `status`
(`idle`/`running`/`succeeded`/`failed`), `last_attempt_at`, `last_success_at`, `last_error`
(exception type + message with secret values masked, max 500 chars),
`consecutive_failures`, `last_run_stats` (counters).

### `document`
| Column | Notes |
|--------|-------|
| `id` | uuid |
| `tenant_id`, `source`, `external_id` | **identity**, unique together. `source` = connector type. Never the title. |
| `source_version` | bigint; must increase for a change to be applied (see below) |
| `content_hash` | SHA-256 of the raw content |
| `title`, `url`, `doc_type`, `metadata` (jsonb) | from the source |
| `acl` | jsonb array of principal strings; see below |
| `object_key`, `content_type`, `content_length` | where the raw content is in object storage |
| `source_updated_at` | when the source last changed it |
| `deleted_at` | tombstone: set when the source deleted it |
| `connector_id` | connector that last wrote it (same tenant) |

Indexes: live documents per tenant/source; GIN on `acl` (`document_acl_visible_idx`, default
`jsonb_ops`, partial: live and complete), used by the visibility filter's `acl ?| principals`;
tenant + title; connector; quarantined documents.

### M2 tables and columns

- `source_identity`: users and groups as each source knows them (unique per tenant, source, kind,
  source id); email + `email_verified`, status, mapped `user_id` (same-tenant FK, at most one active
  identity per user per source), `mapping_method` (`source_id`, `verified_email`, `manual`),
  `mapping_locked`, `members_synced`, `last_seen_run`.
- `source_membership`: group → member (user or group) per source; replaced per group on each sync.
- `document.permission_state` (`complete`/`incomplete`) with a check constraint that an incomplete
  document has an empty ACL; `permission_note`; `acl_observed_at` (ACL updates go by observation
  time); `last_seen_run` (reconciliation sweeps).
- `connector.auth_state` (`not_required`, `pending`, `authorized`, `reauthorization_required`),
  `reconcile_interval_seconds`; `sync_cursor.reconcile_cursor`, `reconcile_run_id`,
  `last_reconcile_at`, `last_reconcile_success_at`.
- `sync_run`: run history (mode, trigger, status, start/finish, counters, error).
- `webhook_event`: verified webhook deliveries (dedupe key per connector, type, hinted ids, processed
  time). No payloads.
- `oauth_state`: SHA-256 of pending OAuth states, expiry.

See [identity-and-permissions.md](identity-and-permissions.md) for how they're used.

### M3: `audit_event`, permission freshness

- `audit_event`: id, tenant, time, actor (`system` or `admin:<token subject>`), action
  (`identity.linked`, `identity.unlinked`, `user.status_changed`, `identity.account_status_changed`,
  `membership.changed`, `access.cross_tenant_denied`, `permissions.revoked_at_source`,
  `permissions.changed_at_source`, `permissions.deleted_at_source`, `permissions.source_check_failed`,
  `permissions.cache_dropped`, `permissions.refresh_requested`), subject, details (ids, reasons,
  counts only). Check constraints on the action format and details shape.
- `sync_cursor.permissions_synced_at`: when the connector last finished a run that would have seen
  every permission change (see [permissions.md](permissions.md#freshness)).

### `chunk` (M4)
One row per chunk: `tenant_id`, `document_id` (same tenant), `document_version`, `ordinal`,
`chunk_key` (sha-256, unique), `heading`, `content`, character span, `token_estimate`,
`embedding vector(768)` + `embedding_model`, `search_tsv` (title A, heading B, text). Indexes:
GIN on `search_tsv`, HNSW (cosine) on `embedding`. **No ACL column**: retrieval joins the document's
live ACL. Details: [search-and-answers.md](search-and-answers.md).

### `document_index`, conversations, feedback (M4)
`document_index`: status (`pending`, `processing`, `indexed`, `failed`, `deleted`), target and indexed
version, attempts, next attempt, lock expiry, last error (≤ 500 chars, never content), chunk count.
`conversation` / `conversation_message` (role, content, status, citations jsonb, evidence ids, model,
latency): composite foreign keys keep them in the owner's tenant. `answer_feedback` (one per user and
answer), `search_feedback` (keyed query hash, never the query).

## ACL representation

`document.acl` (and later `chunk.acl`) is a sorted, de-duplicated JSON array of principals:

| Principal | Meaning |
|-----------|---------|
| `t:<tenant>:all` | everyone in the tenant |
| `g:<tenant>:<group_key>` | members of the group, including members of its subgroups |
| `u:<tenant>:<email>` | one user |
| `i:<tenant>:<source>:<id>` | a source account (mapped to a user through `source_identity`) |
| `s:<tenant>:<source>:<id>` | a source group (members in `source_membership`) |

An empty array means **nobody** can read it. Principals of another tenant are rejected before
anything is written. Groups are stored as groups (not expanded to users), so a membership
change doesn't require rewriting documents.

## Document versions and the version guard

A write is applied only if its version is **strictly greater** than the stored one. Same or
older versions are ignored (`STALE`). So:

- replaying a page after a crash changes nothing;
- an older version arriving late can't overwrite a newer one;
- a deletion carries a version too, and leaves a tombstone, so an older "create" can't
  resurrect a deleted document.

If a newer version has exactly the same content, ACL, title, URL, type and metadata, only
`source_version` is bumped (`UNCHANGED`, no event). Details and the write flow:
[connectors.md](connectors.md#storing-documents).

## Inspecting the data

```sh
docker compose exec postgres psql -U teambrain -d teambrain
```

```sql
SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank;
SELECT slug, name FROM tenant;
SELECT count(*) FROM app_user WHERE tenant_id = (SELECT id FROM tenant WHERE slug = 'kayzen');
SELECT g.group_key, p.group_key AS parent FROM user_group g LEFT JOIN user_group p ON p.id = g.parent_group_id;
SELECT source, count(*) FILTER (WHERE deleted_at IS NULL) AS live, count(*) FILTER (WHERE deleted_at IS NOT NULL) AS deleted
  FROM document GROUP BY source;
SELECT external_id, title, acl FROM document WHERE acl @> '["g:kayzen:hr"]';
SELECT c.name, s.status, s.last_success_at, s.last_run_stats FROM sync_cursor s JOIN connector c ON c.id = s.connector_id;
```
