# Connectors

How content gets from a source into TeamBrain. Implemented in M1 (`apps/core`, module
`connectors`, plus `documents` for storage and events).

```
source ──fetch(page)──> Connector ──SyncPage──> SyncEngine ──> Documents.upsert/delete
                         (per type)              (shared loop)     ├─ SeaweedFS: raw content
                                                                   ├─ Postgres: document row + ACL
                                                                   └─ event_publication ──> Kafka connector.changes
```

## The SPI

Package `com.teambrain.connectors.spi`:

| Type | Role |
|------|------|
| `ConnectorFactory` | One per source type (a Spring bean). `type()`, `validate(config)`, `create(definition, secrets)` |
| `Connector` | `SyncPage fetch(SyncCursor cursor, SyncContext ctx)`: return the page after `cursor` |
| `ConnectorDefinition` | A configured instance: id, tenant, type, name, non-secret config |
| `SecretResolver` | Decrypted credentials on demand (`get("apiToken")`) |
| `SyncCursor` | Opaque string the connector defines (usually small JSON). `SyncCursor.START` = from the beginning |
| `SyncPage` | `documents`, `deletions`, `next` cursor, `hasMore` |
| `SourceDocument` | `externalId`, `version`, `title`, `url`, `docType`, `updatedAt`, `metadata`, `acl`, `content`, `contentType` |
| `DeletedDocument` | `externalId`, `version` |
| `ConnectorException` | A fetch failed; `retryable` decides whether it's retried |
| `SyncContext` | Connector id, tenant, start time; `cancelled()` for long fetches |

A connector only **reads and translates**. It must:

- use a stable `externalId` (never the title);
- give every change a higher `version` than before;
- translate the source's permissions to an `Acl` (see below);
- be resumable from any cursor it returned (pages may be fetched twice after a crash).

Everything else (storage, retries, cursor persistence, locking, events) is the framework's job.

## ACLs

`com.teambrain.permissions.Acl` is a sorted set of principals:
`t:<tenant>:all`, `g:<tenant>:<group-key>`, `u:<tenant>:<email>`. Empty = nobody. A document
whose ACL mentions another tenant is **rejected** (counted as `rejected`, the rest of the page
continues). Groups aren't expanded at write time; nested-group expansion happens at query
time in M2. See [database.md](database.md#acl-representation).

## The sync loop

`SyncEngine.run` (one implementation for every connector):

```
cursor = sync_cursor.cursor (null = START); status = running
loop:
    page = connector.fetch(cursor)            retried on retryable errors, exponential backoff
    for each document: Documents.upsert      version-guarded, idempotent
    for each deletion: Documents.delete
    save page.next as the cursor (+ counters)
until !page.hasMore
status = succeeded | failed (+ sanitised error, consecutive_failures)
```

- **Incremental and resumable**: the cursor is saved after each page, so a crash or
  failure resumes from the last completed page. Replayed pages are no-ops thanks to versions.
- **Bounded memory**: one page at a time.
- **Retries**: `ConnectorException(retryable=true)`, I/O errors, transient DB errors and
  retryable S3 errors are retried `teambrain.connectors.page-retries` times (default 3) with
  backoff starting at `retry-backoff` (default 2s, doubling). Anything else fails the run at once.
- **Errors** are stored as `ExceptionType: message`, with any decrypted secret values replaced
  by `****`, capped at 500 characters.
- **Cancellation**: the engine stops between pages when its thread is interrupted (e.g. on
  shutdown) and records the run as failed; the cursor stays at the last completed page.

Counters per run: `pages`, `created`, `updated`, `deleted`, `unchanged`, `stale`, `rejected`.

## Storing documents

`Documents.upsert` (module `documents`):

1. Reject ACL principals from other tenants.
2. Hash the content (SHA-256). Read the stored row (no lock).
   - version ≤ stored → `STALE`, nothing written.
   - newer, but content/ACL/title/URL/type/metadata identical → bump `source_version` only →
     `UNCHANGED`, no event, nothing uploaded.
3. Upload content to object storage at `{tenantId}/{source}/{urlencoded externalId}/{version}`.
4. In one transaction: re-read the row `FOR UPDATE`, re-check the version, insert/update, and
   publish `DocumentChanged` (`CREATED` / `UPDATED`). If another writer inserted the row in
   between, the transaction is retried once and goes through the normal compare path.

`Documents.delete` sets `deleted_at` + version (`DELETED` event). Deleting an unknown document
leaves a tombstone row (no event) so an older create can't bring it back.

Old object versions are not deleted (a new version gets a new key).

## Object storage

SeaweedFS's S3 API locally (any S3-compatible store works). AWS SDK v2 with path-style
addressing. Settings (`teambrain.storage.*`, defaults from `.env`): endpoint
(`http://localhost:18333`), region, bucket (`teambrain-documents`, created on first use),
access/secret key. Credentials never appear in logs (`StorageProperties.toString()` omits them).

Object metadata: `sha256`, plus the content type. Keys include the tenant id, so tenants are
separated by prefix.

## Events

`DocumentChanged` (module `documents`):

```json
{
  "tenantId": "uuid", "documentId": "uuid", "connectorId": "uuid",
  "source": "acme", "externalId": "doc-00013", "sourceVersion": 1,
  "change": "CREATED | UPDATED | DELETED", "occurredAt": "2026-11-28T09:56:06.512Z"
}
```

- Published only when stored state actually changes. Stale and unchanged writes publish nothing,
  so a no-op sync produces **zero** events.
- Externalised with Spring Modulith `@Externalized` to Kafka topic **`connector.changes`**
  (3 partitions, created at startup since broker auto-create is off), key
  `{tenantId}:{source}:{externalId}`. All changes to one document go to the same partition, in order.
- **Outbox**: the event is stored in `event_publication` in the same transaction as the document
  change and sent to Kafka after commit. If Kafka is down the row stays incomplete and is
  re-sent on restart (`republish-outstanding-events-on-restart`). Delivery is at-least-once;
  consumers should dedupe on `(documentId, sourceVersion)`.
- The payload carries ids only, no content or ACL. Consumers must read the document and honour
  its ACL.

Watch events locally:

```sh
docker exec teambrain-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 \
  --topic connector.changes --from-beginning --formatter-property print.key=true --max-messages 5
```

## Scheduling and locking

- `ConnectorScheduler` ticks every `teambrain.connectors.scheduler.tick` (default 1 min, first
  tick after 30 s) and starts every enabled connector whose last attempt is older than its
  interval (`sync_interval_seconds`, else `teambrain.connectors.default-sync-interval`, default
  **5 minutes**). Disable with `TEAMBRAIN_SCHEDULER_ENABLED=false`.
- Each sync runs on its own virtual thread, so a slow connector doesn't hold up the others.
- **One sync per connector across all instances**: a Postgres session-level advisory lock
  (`pg_try_advisory_lock(0x54420001, hash(connector id))`) held on a dedicated pooled connection
  for the whole run. A second instance (or a manual trigger) that can't get it skips that
  connector (scheduler) or gets `409 Conflict` (API). If the process dies, Postgres drops the
  connection and the lock. Verified with two app instances running side by side.
- Each running sync holds one database connection for its lock (pool default: 10).

## Secrets

`connector_secret` rows are AES-256-GCM encrypted by the app (`SecretCipher`): random 96-bit
nonce per value; `connectorId:name` as associated data, so ciphertext copied to another row
won't decrypt. Key: `TEAMBRAIN_SECRETS_KEY` (base64, 32 bytes) + `TEAMBRAIN_SECRETS_KEY_ID`.

**Local-dev limitation:** the key sits in `.env`, and `.env.example` ships a placeholder
value. Anyone with the `.env` and a database dump can decrypt. A deployment must use a real
secret manager/KMS and its own key. Rotation would re-encrypt rows with a new `key_id`
(not built yet).

The API never returns secret values (only `secretNames`), and rejects credential-looking keys
in `config`.

## Admin API

**Development only: no authentication yet** (M2 adds Keycloak-based auth). The app listens on
`127.0.0.1` only; don't expose it.

| Request | Result |
|---------|--------|
| `POST /api/v1/admin/connectors` | Register. Body: `tenant`, `type`, `name`, `config`, `secrets`, `enabled` (default true), `syncIntervalSeconds` (≥ 60). `201` + `Location`; `400` invalid/unknown tenant or type/credentials in config; `409` tenant already has a connector of this type |
| `GET /api/v1/admin/connectors?tenant=acme` | List with sync status |
| `GET /api/v1/admin/connectors/{id}` | One connector + sync status + last run counters |
| `POST /api/v1/admin/connectors/{id}/sync` | Start a sync in the background: `202`; `409` if running or disabled; `404` unknown |

Errors are RFC 9457 problem details. One connector per type per tenant for now, because the
type is also the document `source` (two Jira sites would need a source like `jira:site-a`).

```sh
curl -s localhost:8080/api/v1/admin/connectors?tenant=acme | jq
curl -s -X POST localhost:8080/api/v1/admin/connectors/<id>/sync
```

## Acme connector (`type: acme`)

Reads the dataset written by the [Acme generator](../../acme/README.md).

- Config: `path` (dataset directory), `pageSize` (default 200).
- Reads `objects/documents.jsonl`, `tickets.jsonl`, `chats.jsonl` line by line, in that order.
- `externalId` = object id (`doc-00013`, `tkt-00001`, `chat-00001`); `version` from the file.
- Content stored: `# {title}\n\n{body}` as Markdown. Metadata: the object's metadata plus
  `collection`, `author`, `created_at`.
- ACL: `{"company": true}` → `t:acme:all`; `{"groups": [...]}` → `g:acme:<key>`;
  `{"users": [...]}` → `u:acme:<email>`.
- `"deleted": true` rows become deletions.
- Cursor `{"fingerprint": sha256 of the three files, "offset": n, "complete": bool}`. A complete
  pass over unchanged files makes the next sync a no-op without reading anything. If the files
  change, the next sync walks them again and only objects with a higher version are written.
- Missing dataset → failed run: `Acme dataset not found at ... (run make acme-generate)`.

Measured locally: first sync 10 pages, **1,995 created + 5 tombstones**, ~9 s. Second sync:
1 empty page, 0 changes, 0 events.

## GitLab Handbook connector (`type: gitlab-handbook`)

The public [GitLab handbook](https://handbook.gitlab.com), from a local clone of its source
repository **https://gitlab.com/gitlab-com/content-sites/handbook** (branch `main`; the repo
is linked from the site, and verified via the GitLab API to be public).

**Licence/attribution:** the handbook content is published under
[CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/) (linked in the site footer);
the repository's `LICENSE` file covers GitLab's code (MIT). Each stored page keeps
`metadata.source_repository`, `metadata.license` and its URL for attribution. Don't present
handbook text as TeamBrain's own.

- `make handbook-clone`: partial (`--filter=blob:none`), sparse (`content/handbook` only)
  clone into `.data/gitlab-handbook` (~150 MB, ~1 minute). `make handbook-update`: `git pull --ff-only`.
  Syncs never touch the network.
- Config: `repoPath` (required), `contentDir` (default `content/handbook`), `baseUrl`
  (default `https://handbook.gitlab.com`), `pageSize` (100), `maxFileBytes` (1,000,000).
- Only `*.md` under `contentDir`; files over `maxFileBytes` or containing NUL bytes are skipped.
- `externalId` = repository-relative path (`content/handbook/values/_index.md`).
- Title from front matter `title:`, else the first `# heading`, else the file name.
  `description:` kept in metadata. URL from front matter `url:` if present, else from the path
  (`content/handbook/a/_index.md` → `/handbook/a/`, `a/b.md` → `/handbook/a/b/`).
- ACL: **`t:<tenant>:all`** for every page (public content).
- Cursor `{"commit", "target", "version", "offset", "lastVersion"}`: `commit` is the last fully
  synced commit. If HEAD equals it, the sync is a no-op. Otherwise only files from
  `git diff --name-status --no-renames commit HEAD` are processed (A/M → upsert, D → delete;
  renames = delete + add). No cursor yet → full listing (`git ls-tree`).
- Versions: git has no per-file version, so all pages in a pass get the pass's start time in ms
  (always above the previous pass's).
- If the cursor's commit no longer exists (history rewritten), it falls back to a full scan;
  **deletions since then are missed** in that case (logged).
- Missing clone → failed run: `handbook repository not found at ... (run: make handbook-clone)`.

Measured locally (HEAD 3f489816f1, 27 Nov 2026): first sync 43 pages, **4,206 pages created**,
~25 s. Second sync: no-op.

## Adding a connector

1. Create `com.teambrain.connectors.<name>` with a `ConnectorFactory` `@Component` and a
   `Connector`.
2. Pick a stable external id and a monotonically increasing version per document.
3. Map source permissions to `Acl`; if you can't determine them, use `Acl.nobody()` (deny), never
   tenant-wide by default.
4. Put credentials in `secrets` and read them via `SecretResolver`; never log them or put them
   in exception messages.
5. Test against a local fixture (see `AcmeConnectorTests`, `HandbookConnectorTests`): first sync,
   no-op second sync, update, ACL change, delete, stale version, resume, missing source.
