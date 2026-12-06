# Connectors

How content gets from a source into TeamBrain (`apps/core`, module `connectors`, plus `documents`
for storage and events). Built in M1, extended in M2 with real sources (Google Drive, Confluence,
Jira, Slack), source identities, permission sync, webhooks, reconciliation and OAuth. Setup per
source: [docs/connectors](../connectors/README.md). Permission model:
[identity-and-permissions.md](identity-and-permissions.md).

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
| `ConnectorFactory` | One per source type (a Spring bean). `type()`, `validate(config)`, `create(definition, credentials)`; optional `oauth()`, `requiredScopes()`, `requiredSecrets()`, default sync/reconcile intervals |
| `Connector` | `SyncPage fetch(SyncCursor cursor, SyncContext ctx)`; optional `testConnection()` |
| `ConnectorDefinition` | A configured instance: id, tenant, type, name, non-secret config |
| `Credentials` | Decrypted secrets (`get("apiToken")`) and OAuth access tokens (`accessToken()`, refreshed automatically) |
| `SyncCursor` | Opaque string the connector defines (usually small JSON). `SyncCursor.START` = from the beginning |
| `SyncPage` | `documents`, `deletions`, `next` cursor, `hasMore`; optional `identities` (source users/groups/members), `seen` and `sweeps` (deletion detection) |
| `SourceDocument` | `externalId`, `version`, `title`, `url`, `docType`, `updatedAt`, `metadata`, `acl`, `content`, `contentType`, `permissionsComplete` (+ note) |
| `DeletedDocument` | `externalId`, `version` (`UNKNOWN_VERSION` when the source doesn't say) |
| `ConnectorException` | Kind `TRANSIENT`, `RATE_LIMITED` (+ Retry-After), `AUTH`, `PERMANENT` |
| `SyncContext` | Connector id, tenant, start time, mode (`INCREMENTAL`/`RECONCILE`), run id, webhook `hints`; `cancelled()` |
| `ConnectionTest`, `OAuthSpec` | Test-connection result; OAuth authorization-code settings |

`connectors.spi` is a Spring Modulith named interface so `admin` can return `ConnectionTest`.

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
- **Retries**: transient errors (5xx, I/O, transient DB/S3) and rate limits are retried
  `teambrain.connectors.page-retries` times (default 3): exponential backoff from `retry-backoff`
  (2 s) with jitter, or exactly the server's `Retry-After` for 429s (capped at 10 min). Google's
  403 `rateLimitExceeded` counts as a rate limit. `AUTH` errors set `authState =
  reauthorization_required` and stop; other errors fail the run. The page's checkpoint is kept, so
  only that page is retried, never the whole sync.
- **Modes**: incremental runs continue from the cursor. Reconcile runs (`POST …/reconcile`, or the
  scheduler at the reconcile interval) walk the whole source with their own cursor and a run id that
  survives resume; everything seen is marked, and when the pass *completes* the declared sweep scopes
  delete what wasn't seen (and identities not seen are marked deleted). A failed pass sweeps nothing.
- **Webhook hints**: ids from verified webhooks are handed to the next run, which re-checks them
  first; the events are marked processed only when that run succeeds.
- **Identities**: a page's identity batch is stored before its documents.
- **History**: every run is a `sync_run` row (mode, trigger, duration, counters, error).
- **Errors** are stored as `ExceptionType: message`, with any decrypted secret values replaced
  by `****`, capped at 500 characters.
- **Cancellation**: the engine stops between pages when its thread is interrupted (e.g. on
  shutdown, which waits up to 10 s) and records the run as failed; the cursor stays at the last
  completed page. Runs still marked `running` after a crash are marked failed (`interrupted
  (instance stopped)`) on the next start, for connectors whose advisory lock nobody holds.
- **Reconcile backoff**: after n failed reconciles in a row the next waits min(reconcile interval,
  sync interval × 2^n), and incremental syncs run meanwhile; after
  `reconcile-restart-after-failures` (3) the pass starts over instead of resuming.
- **Rejected credentials**: `reauthorization_required` stops scheduled, webhook and late-check
  calls for every connector (not only OAuth ones); new secrets, a config change or a successful
  manual sync clear it.
- **Limits**: `scheduler.max-concurrent-syncs` counts every sync the instance runs; a manual sync
  beyond it gets 409 ("try again"), a webhook's hint waits for the next tick. Suspended workspaces
  aren't synced.
- **Malformed items**: an item a connector can't map (bad date, missing field, broken JSON line) is
  skipped and counted as `rejected`; a reconcile treats it as seen, so its stored copy isn't swept.
- **Housekeeping** (daily, `teambrain.connectors.purge`): expired `oauth_state`, webhook events
  processed over 30 days ago, runs older than 90 days beyond each connector's latest 20.
- **Outbound safety**: Atlassian `siteUrl` must be `https://<name>.atlassian.net`
  (`allowed-site-suffixes`); redirects are followed only within the same host; JSON responses are
  capped (`max-response-bytes`, 32 MB); webhook bodies over 1 MB get 413; every webhook rejection
  (unknown connector, wrong type, bad signature) is the same 401.

Counters per run: `pages`, `created`, `updated`, `permissionsUpdated`, `deleted`, `unchanged`,
`stale`, `rejected`, `quarantined`, `identities`, `retries`, `rateLimited`.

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

A deletion *without* a version (`UNKNOWN_VERSION`: reconcile sweeps, connector removal, the late
permission check, Drive "removed", webhook hints for items that are gone) keeps the stored version
and sets `document.deleted_unversioned`. Writing that version (or a newer one) again revives the
document (`UPDATED` event, so indexing and the graph pick it up again): removing a connector and
adding it back, or a sweep that deleted something by mistake, loses nothing. A deletion that
carries a version still rejects every version up to it. (V16 converted older tombstones this way.)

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
  "source": "kayzen", "externalId": "doc-00013", "sourceVersion": 1,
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
- Consumers: the [sensitive-data worker](../../workers/sensitive-data/README.md) (group
  `sensitive-data`; reads indexed text through core's internal API, commits after reporting). Inside
  core, indexing and the `sensitive` module (which removes a deleted document's findings) listen to
  the in-process event, not to Kafka.

Watch events locally:

```sh
docker exec teambrain-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 \
  --topic connector.changes --from-beginning --formatter-property print.key=true --max-messages 5
```

## Scheduling and locking

- `ConnectorScheduler` ticks every `teambrain.connectors.scheduler.tick` (default 1 min, first
  tick after 30 s). For each enabled (and, for OAuth types, authorized) connector it starts a
  **reconcile** if the reconcile interval has passed since the last successful one, otherwise an
  **incremental** sync if its interval has passed or webhook events are waiting. Intervals: the
  connector's own, else the type's default (2 min for the real sources), else
  `teambrain.connectors.default-sync-interval` (5 min). Disable with
  `TEAMBRAIN_SCHEDULER_ENABLED=false`.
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
secret manager/KMS and its own key. Rotation: set a new active key and list the old one in
`TEAMBRAIN_SECRETS_PREVIOUS_KEYS` (`id=base64,...`); values written with it are re-encrypted with
the active key when next read.

The API never returns secret values (only `secretNames`), and rejects credential-looking keys
in `config`.

## Admin API

Requires a Keycloak access token with realm role **`teambrain-admin`** (`make admin-token` gives one
locally); no token → 401, wrong role → 403. The app still listens on 127.0.0.1 by default.

| Request | Result |
|---------|--------|
| `POST /api/v1/admin/connectors` | Register. Body: `tenant`, `type`, `name`, `config`, `secrets`, `enabled`, `syncIntervalSeconds` (≥ 60), `reconcileIntervalSeconds` (≥ 300). `201`; `400` invalid config / credentials in config / unknown tenant or type; `409` duplicate type |
| `GET /api/v1/admin/connectors?tenant=kayzen`, `GET …/{id}` | Config, `authState`, `secretNames`, `missingSecrets`, `requiredScopes`, sync status, document counts (live/deleted/quarantined) |
| `PATCH …/{id}` | Name, config, enabled, intervals (`reset*` flags restore defaults) |
| `PUT …/{id}/secrets` | Set/replace secrets (write-only) |
| `POST …/{id}/test` | Connection test: `{ok, detail, info}` |
| `POST …/{id}/authorize` | OAuth authorize URL (single-use state, 10 min) |
| `POST …/{id}/sync`, `POST …/{id}/reconcile` | Start in background: `202`; `409` running/disabled/unauthorized |
| `GET …/{id}/runs?limit=` | Run history |
| `DELETE …/{id}` | Tombstone its documents, then remove it |
| `GET /api/v1/admin/identities?tenant=&source=&unmapped=` | Source identities |
| `PUT /api/v1/admin/identities/{id}/mapping`, `DELETE …/mapping/lock` | Manual mapping / unlock |

Open but self-verifying: `GET /api/v1/oauth/callback` (state) and `POST /api/v1/webhooks/{connectorId}`
(signatures). See [webhooks](#webhooks).

Errors are RFC 9457 problem details. One connector per type per tenant for now, because the
type is also the document `source` (two Jira sites would need a source like `jira:site-a`).

## OAuth

From the web app (Admin → Connections) a workspace admin enters the OAuth client of *their* app at
the provider (Google Cloud, Slack, Atlassian), TeamBrain stores the secret encrypted and returns the
provider's authorization URL; the provider redirects to `/api/v1/oauth/callback`, which for a
browser stores the tokens, starts the first sync and redirects to
`${TEAMBRAIN_WEB_URL}/admin/connections?connected=<id>` (or `?error=…`). API clients get JSON.


Authorization-code flow for `gdrive`, `confluence`/`jira` with `authMode: oauth`, and `slack`. The
client secret is a connector secret; `/authorize` stores a SHA-256 of a random state (single use,
10 minutes) and returns the provider URL; the callback consumes the state, exchanges the code and
stores `oauth.access_token`, `oauth.refresh_token`, `oauth.expires_at` encrypted (never listed).
Access tokens are refreshed a minute before expiry and after a 401; a rejected refresh sets
`reauthorization_required`. Redirect URI: `TEAMBRAIN_OAUTH_REDIRECT_URI`
(default `http://localhost:8080/api/v1/oauth/callback`).

## Webhooks

`POST /api/v1/webhooks/{connectorId}`, no login:

| Source | Verification | Hint |
|--------|--------------|------|
| Slack | `X-Slack-Signature` v0 HMAC-SHA256 of `v0:<ts>:<body>` with secret `signingSecret`; timestamp within 5 minutes; `url_verification` answered | `<channel>/<thread ts>` |
| Jira | `X-Hub-Signature: sha256=` HMAC of the body with secret `webhookSecret` | issue id |
| Confluence | same as Jira | page id |

No secret configured → 403; bad signature → 401. Deduplicated per connector by event id
(`event_id`, `X-Atlassian-Webhook-Identifier`, or a hash of the body), stored without the payload,
and a sync is started (or picked up by the next scheduler tick if one is running). Webhooks are
hints, never the source of truth: the connector re-reads the item, and reconciliation catches
anything a webhook missed.

## Kayzen connector (`type: kayzen`)

Reads the dataset written by the [Kayzen generator](../../kayzen/README.md).

- Config: `path` (dataset directory), `pageSize` (default 200).
- Reads `objects/documents.jsonl`, `tickets.jsonl`, `chats.jsonl` line by line, in that order.
- `externalId` = object id (`doc-00013`, `tkt-00001`, `chat-00001`); `version` from the file.
- Content stored: `# {title}\n\n{body}` as Markdown. Metadata: the object's metadata plus
  `collection`, `author`, `created_at`.
- ACL: `{"company": true}` → `t:kayzen:all`; `{"groups": [...]}` → `g:kayzen:<key>`;
  `{"users": [...]}` → `u:kayzen:<email>`.
- `"deleted": true` rows become deletions.
- Cursor `{"fingerprint": sha256 of the three files, "offset": n, "complete": bool}`. A complete
  pass over unchanged files makes the next sync a no-op without reading anything. If the files
  change, the next sync walks them again and only objects with a higher version are written.
- Missing dataset → failed run: `Kayzen dataset not found at ... (run make kayzen-generate)`.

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
4. Put credentials in `secrets` and read them via `Credentials` (OAuth: implement `oauth()` and use
   `accessToken()`); never log them or put them in exception messages.
5. Use `SourceHttp` for HTTP: it maps 429/5xx/401/403/404 to the right errors and keeps tokens out
   of messages. Quarantine (`withIncompletePermissions`) instead of guessing permissions; use
   `Grants` when several permission sets must all hold.
6. For deletions you can't observe incrementally, implement reconcile: walk everything and declare
   sweep scopes.
5. Test against a local fixture (see `KayzenConnectorTests`, `HandbookConnectorTests`): first sync,
   no-op second sync, update, ACL change, delete, stale version, resume, missing source.
