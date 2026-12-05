# Project Progress

- **Current milestone:** M6 — Knowledge graph & agents, v0.6 (**complete with documented limits**)
- **Current stage:** M6 done. Next: M7 (Slack bot, MCP server; not started)
- **Last updated:** 2026-11-29

Status values: `NOT STARTED` · `IN PROGRESS` · `DONE` · `BLOCKED`

> The milestone titles and stage breakdown below beyond M1-A are a provisional
> outline. Reconcile them with the project plan and update this file if they differ.

## Milestones

| # | Milestone | Scope (summary) | Status |
|---|-----------|-----------------|--------|
| M1 | Foundation | Repository, infrastructure, core app, schema, Kayzen data, Keycloak, connectors, CI | DONE (with warnings) |
| M2 | Real connectors | Google Drive, Confluence, Jira, Slack; source identities, permission sync, webhooks, reconciliation, OAuth, admin auth | DONE (with warnings) |
| M3 | Permissions you can prove (v0.3) | Principals, nested groups, principalsOf + Redis cache + invalidation, early filter, late check with source re-verification, audit, oracle + property leak tests | DONE (with warnings) |
| M4 | Indexing and permission-aware search (v0.4) | Tika extraction, chunking, embeddings, pgvector + full-text hybrid search, reranking, web app | DONE (with warnings) |
| M5 | Answers and MVP (v0.5) | Grounded answers with validated citations, streaming, conversations, evaluation suite, chat redesign, workspace admin, demo content | DONE |
| M6 | Knowledge graph and agents (v0.6) | Entities (incl. incidents), evidence-backed relationships, permission-aware graph API and exploration, Expert Finder in chat, bounded tool-using agents, hash-approved actions (simulated execution), agent/action audit | DONE (with documented limits) |
| M7 | Slack bot and MCP server | TeamBrain where people work | NOT STARTED |
| M8 | Hardening and demo deployment | Sensitive-data handling, live-source verification, AWS demo | NOT STARTED |

> Note on numbering: the sections below were written as the work happened. The knowledge graph and
> Expert Finder were first filed under "M5" (section "M5 — Knowledge graph & expert finder"); in
> the project roadmap they belong to **M6**, together with agents and approved actions. M5 proper is
> the answers/MVP work (M4 answers, the product rework and the answer quality passes).

## M1 stages

| Stage | Description | Status |
|-------|-------------|--------|
| M1-A | Repository foundation | DONE |
| M1-B | Local infrastructure with Docker Compose: PostgreSQL/pgvector, Redis, Kafka, SeaweedFS | DONE |
| M1-C | Spring Boot core foundation and Spring Modulith module boundaries | DONE |
| M1-D | Database schema and Flyway migrations | DONE |
| M1-E | Kayzen Technology deterministic data generator | DONE |
| M1-F | Keycloak realm and identity seed (`make seed`) | DONE |
| M1-G | Connector framework: SPI, sync engine, version guard, S3, events, scheduler, locks, admin API | DONE |
| M1-H | Kayzen connector | DONE |
| M1-I | GitLab handbook connector | DONE |
| M1-J | CI, integration tests, docs, audit | DONE |

## M1-A — Repository foundation

### Completed work

- Repository layout with placeholder READMEs: `apps/`, `workers/`, `kayzen/`, `infra/`,
  `evals/`, `docs/runbooks/`.
- `README.md` with goals, architecture, stack, structure, prerequisites, status,
  security principles, and commands.
- Architecture docs: [overview](architecture/overview.md),
  [modules](architecture/modules.md).
- [ADR 0001 — Modular monolith](adr/0001-modular-monolith.md).
- [Development conventions](development-conventions.md).
- [Learning log — week 01](learning-log/week-01.md).
- `.gitignore`.
- `Makefile` with `help` (working) and `up`, `down`, `seed`, `test`, `eval`
  (fail with a clear "not implemented" message).

### Pending work

None. Committed (`640ad01 chore: initialize TeamBrain repository`).

### Verification results

Checks run on 2026-11-28:

| Check | Result |
|-------|--------|
| `make help` lists all six targets and exits 0 | Pass |
| `make up`, `down`, `seed`, `test`, `eval` each print "NOT IMPLEMENTED" and exit non-zero | Pass |
| All relative Markdown links resolve to existing files | Pass |
| `.gitignore` ignores sample build/cache/secret paths | Pass |
| `.gitignore` does not ignore sample source, test, migration, and doc paths | Pass |
| No secrets or `.env` files in the repository | Pass |

## M1-B — Local Docker infrastructure

Scope: PostgreSQL (pgvector), Redis, Kafka, SeaweedFS for local development only.
Keycloak and Ollama were explicitly out of M1-B scope and will be added in the
milestones that need them. No schemas, topics, buckets, or application code.

### Completed work

- [`infra/docker-compose.yml`](../infra/docker-compose.yml): four services with
  pinned multi-arch images, named volumes, a dedicated `teambrain` network,
  health checks, ports bound to `127.0.0.1`, and required variables enforced with
  `${VAR:?}`.

  | Service | Image |
  |---------|-------|
  | PostgreSQL 17.12 + pgvector 0.8.7 | `pgvector/pgvector:0.8.7-pg17-bookworm` |
  | Redis 8.8.4 | `redis:8.8.4-alpine` |
  | Kafka 4.3.2 (KRaft, single node) | `apache/kafka:4.3.2` |
  | SeaweedFS 4.54 (`mini` mode) | `chrislusf/seaweedfs:4.54` |

- [`infra/redis/redis.conf`](../infra/redis/redis.conf): AOF persistence, 256 MB
  cap, `noeviction`.
- [`.env.example`](../.env.example): every variable, with dev placeholders only.
- [`infra/scripts/check.sh`](../infra/scripts/check.sh): 26 PASS/FAIL checks,
  non-zero exit on any failure.
- [`infra/scripts/reset.sh`](../infra/scripts/reset.sh): destructive reset with a
  typed `delete` confirmation.
- Makefile: `infra-up`, `infra-down`, `infra-ps`, `infra-logs`, `infra-check`,
  `infra-config`, `infra-reset`. `up`/`down` are now aliases.
- Docs: [local infrastructure runbook](runbooks/local-infrastructure.md),
  `infra/README.md`, root `README.md`, and
  [architecture overview](architecture/overview.md) status labels.

### Pending work

- Owner review and commit.
- Not yet run on an x86_64 machine or on Linux (the images are multi-arch).

### Verification results

All checks below were run on 2026-11-28 on macOS, Apple Silicon (arm64), Docker
29.9.3 client / 29.2.0 server, Compose 5.7.1.

| Check | Result |
|-------|--------|
| `bash -n` syntax check of both scripts | Pass (shellcheck not installed, not run) |
| `make infra-config` without `.env` → clear error, non-zero exit | Pass |
| `make infra-config` with an empty required variable → names the variable, non-zero exit | Pass |
| `.env` ignored by git, `.env.example` not ignored | Pass |
| Resolved config: every port published on `127.0.0.1` only | Pass |
| `make infra-check` with the stack down → 20 FAIL lines, non-zero exit | Pass |
| `make infra-up` → all 4 services healthy (~7 s with images cached) | Pass |
| `make infra-check` → 26/26 PASS, exit 0 | Pass |
| Negative: wrong S3 secret in `.env` → S3 round trip FAIL, non-zero exit | Pass |
| Negative: Redis stopped → `state=exited` reported, non-zero exit | Pass |
| Redis rejects unauthenticated clients (NOAUTH); S3 rejects anonymous requests (403) | Pass |
| Kafka host listener: raw Metadata request from the host returns the broker advertised as `localhost:19092` | Pass |
| Kafka produce/consume smoke test on internal listener | Pass |
| Persistence: database, Redis key, Kafka message, S3 object survive `infra-down` + `infra-up` (containers removed) | Pass |
| `infra-reset` aborts with no terminal and no confirmation; aborts on a wrong word; aborts on interactive "nope" | Pass (volumes kept) |
| `infra-reset` with confirmation removes exactly the 4 volumes, containers, and network | Pass |
| Fresh start after reset → healthy, 26/26 PASS, earlier test data gone | Pass |
| Changing the S3 secret + `make infra-up` → old secret 403, new secret 200 | Pass |
| Runbook examples run: host `psql`, AWS CLI S3 round trip, Kafka CLI, Redis/Postgres `exec` | Pass |
| Idle memory use | ~390 MB total (Kafka ~300 MB) |
| All relative Markdown links and anchors resolve | Pass |

## M1-C — Core application foundation

Scope: Spring Boot application skeleton, Spring Modulith module boundaries, API
foundation endpoint, actuator health, error-response foundation, and configuration.
No business functionality, authentication, persistence, messaging, or connections
to the M1-B infrastructure.

### Completed work

- `apps/core`: Gradle build (Kotlin DSL) with wrapper 9.9.3 (distribution SHA-256
  pinned), Java 25 toolchain, Spring Boot 4.1.3, Spring Modulith 2.1.3. Runtime
  dependencies: webmvc, actuator, modulith-api only. Compiles with
  `-Xlint:all -Werror`.
- 13 modules under `com.teambrain`, following
  [modules.md](architecture/modules.md). 12 are declared but empty;
  `platform` is implemented. Every module declares `allowedDependencies`.
- `GET /api/v1/ping` foundation endpoint; `ApiPaths.V1` base path.
- Actuator: only `health` exposed (status only), plus liveness and readiness probes.
- RFC 9457 problem-detail error handling: generic 500 with `errorId`; nothing
  leaked.
- Configuration: `application.yaml` + `application-local.yaml` (default profile),
  with `SERVER_PORT`, `SERVER_ADDRESS` (default `127.0.0.1`), and
  `SPRING_PROFILES_ACTIVE`.
- Tests: context, ping, health/actuator exposure, error handler, Modulith
  verification, and negative boundary fixtures (28 tests).
- Makefile: `app-build`, `app-test`, `app-modules`, `app-run`, `app-check`.
  `make test` now runs `app-test`.
- `apps/core/scripts/check.sh`: PASS/FAIL smoke check of a running app.
- Docs: [apps/core/README.md](../apps/core/README.md),
  [modules.md](architecture/modules.md), [overview](architecture/overview.md),
  [development conventions](development-conventions.md), root README,
  [learning log](learning-log/week-01.md).

### Pending work

- Owner review and commit. M1-B is also still uncommitted.
- Java formatter (Spotless) deliberately not configured yet. See
  [conventions](development-conventions.md#code-formatting).
- No CI pipeline yet.

### Verification results

All checks below were run on 2026-11-28 on macOS, Apple Silicon, Temurin JDK 25.

| Check | Result |
|-------|--------|
| `./gradlew clean build` (warnings as errors, all tests, bootJar) | Pass |
| Test suite | 28 tests, 0 failed (Health 13, Modularity 3, Boundary enforcement 5, Context 1, Error handler 3, Ping 3) |
| Spring Modulith `verify()` on the real application | Pass; 13 modules detected |
| Negative fixtures: internal access, undeclared dependency, cycle → rejected; valid control → no violations | Pass |
| Mutation test on real code: `answers` → `platform.internal` type | Build failed as expected ("depends on non-exposed type"); reverted |
| Mutation test on real code: `answers` → `documents` | Build failed as expected ("Allowed targets: search, permissions, shared, platform"); reverted |
| Packaged jar started; `local` profile active by default; startup < 1 s | Pass |
| App binds to `127.0.0.1` only; request to the LAN IP fails | Pass |
| HTTP checks over a real socket: ping 200, 405/404 problem+json, health status only, `/actuator/env` and `/actuator/heapdump` 404, `/actuator` lists only health | Pass |
| `make app-check` with app running → 9/9 PASS; with app stopped → FAIL, non-zero exit | Pass |
| `SERVER_PORT=18080 SPRING_PROFILES_ACTIVE=prodlike` override honoured | Pass |
| `make app-build`, `app-test`, `app-modules`, `app-run`, `test` | Pass |
| shellcheck on scripts | Not run (shellcheck not installed); `bash -n` passed |
| Linux / x86_64 build | Not run |

## M1-D…J — Schema, data, identity, connectors, CI

All run on 2026-11-28, macOS / Apple Silicon, Docker 29, JDK 25, Python 3.14 (generator also
targets 3.10+, CI uses 3.12).

### Completed work

- **D:** Flyway V1–V6: pgvector; `tenant`, `app_user`, `user_group` (tree), `group_member`
  (user or group members); Modulith `event_publication` (v2 schema copied from the jar);
  `connector`, encrypted `connector_secret`, `sync_cursor`; `document` (identity, version,
  ACL, object key, tombstone); empty `chunk` with `vector` + tsvector. Composite same-tenant
  FKs everywhere ([database.md](architecture/database.md)).
- **E:** `kayzen/kayzen_gen` (Python, Faker 40.63.0 pinned, `en_IN`): 200 employees, 12 nested
  teams + 2 groups, 2,000 objects (900 documents, 660 tickets, 440 chats, 5 deleted at source),
  planted cases, `truth.json`; deterministic CLI with safe overwrite ([kayzen/README.md](../kayzen/README.md)).
- **F:** Keycloak 26.8.2 in Compose (realm file, `teambrain-web` PKCE client with groups claim);
  `make seed` loads Postgres (Java task) and Keycloak (partial import, same user ids), then
  cross-verifies ([infra/keycloak/README.md](../infra/keycloak/README.md)).
- **G:** connector SPI, `SyncEngine` (per-page cursor, retries, cancellation, sanitised errors),
  version-guarded `Documents` store, S3 `ObjectStore`, `DocumentChanged` → Kafka
  `connector.changes` via the Modulith outbox, scheduler (5 min default) with Postgres advisory
  locks, AES-256-GCM connector secrets, admin API ([connectors.md](architecture/connectors.md),
  [ADR 0002](adr/0002-connector-sync-model.md)).
- **H:** Kayzen connector (JSONL, fingerprint + offset cursor, ACL mapping, deletions).
- **I:** GitLab handbook connector (local partial/sparse clone of
  gitlab.com/gitlab-com/content-sites/handbook, git-diff cursor, tenant-wide ACL, CC BY-SA 4.0
  attribution in metadata); `make handbook-clone` / `handbook-update`.
- **J:** `.github/workflows/ci.yml` (core build + Testcontainers tests, generator lint/tests,
  compose/script/realm validation); docs: [database](architecture/database.md),
  [connectors](architecture/connectors.md), [CI](ci.md),
  [seed & ingest runbook](runbooks/seed-and-ingest.md), READMEs; audit fixes below.

### Verification results

| Check | Result |
|-------|--------|
| Flyway from an empty database (Testcontainers, every test run) and on the dev DB | PASS (V1–V6) |
| `SchemaMigrationTests`: order, tables, constraints, tenant isolation, chunk empty | PASS (15) |
| Version guard: newer/same/older, out-of-order, unchanged-bump, ACL-only, delete/tombstone/restore, cross-tenant ACL | PASS (10) |
| Generator: determinism (byte-identical), counts, nesting, ACL truth, planted cases, fake-id rules, safe overwrite | PASS (19 pytest, ruff clean) |
| `make seed`: 200 users / 14 groups / 222 memberships in Postgres **and** Keycloak; `kayzen-verify` agrees on ids, nesting, every membership | PASS |
| `make seed` again: 0 added / 0 removed, Keycloak 210 overwritten, same counts | PASS (idempotent) |
| Sync engine: paging, cursor resume, retries + limit, non-retryable failure, rejected docs, secrets masked | PASS (11) |
| Advisory lock: second holder refused, incl. another DB session; two live app instances never synced the same connector concurrently | PASS |
| Kafka: events on `connector.changes`, key = tenant:source:externalId, same partition, outbox completed | PASS |
| Admin API over HTTP: 201/400/404/409/202, no secret values in responses | PASS (6 tests + live curl) |
| Kayzen connector tests (first sync, no-op, update, ACL change, delete, stale, resume, missing data) | PASS (6) |
| Handbook connector tests on temporary git repos (no network) | PASS (7) |
| `make ingest` (real data): Kayzen 1,995 created + 5 tombstones; handbook 4,206 created; 6,201 Kafka messages, 0 unsent | PASS |
| `make ingest` again: both connectors `pages=1`, all counters 0, no new Kafka messages | PASS |
| Every live document has a non-empty ACL and an object in SeaweedFS; HR doc ACL `["g:kayzen:hr"]`; handbook ACL `["t:kayzen:all"]` | PASS |
| `make test`: 100 Java tests + 19 Python tests | PASS |
| `make infra-check` (now incl. Keycloak realm + admin login) | PASS; negative test with wrong password FAILs as expected |
| `actionlint` on the workflow; CI `config` job simulated locally | PASS |
| CI workflow on GitHub | NOT TESTED (not pushed) |
| Full reset → `make up` → `make seed` → `make ingest` on empty volumes | NOT TESTED as one run (would delete your local data). Each step was run from empty state earlier in the session (first Flyway run, first Keycloak realm import, first ingest) |
| Linux / x86_64 | NOT TESTED |

### Audit findings

| Finding | Severity | Status |
|---------|----------|--------|
| `document.connector_id` could reference another tenant's connector | High | FIXED (V6 composite FK + tests) |
| Concurrent first insert of a document returned `STALE` and dropped the write | Medium | FIXED (transaction retried once) |
| `infra-check` didn't cover Keycloak | Medium | FIXED |
| Test containers stopped by the first closed Spring context → 30 s hang per context at shutdown | Medium | FIXED (suite 2m23s → 18s) |
| Admin API is unauthenticated | High (by design for M1) | OPEN: loopback-only bind; auth is M2 |
| Secrets key lives in `.env`; `.env.example` ships a dev key | Medium | OPEN: documented; real deployments need KMS |
| ACLs are stored but **not enforced** on any read path (there is none yet besides admin) | — | OPEN: M2 |
| `event_publication` rows are kept forever | Low | OPEN |
| Kafka outbox re-sends only on restart (no periodic resubmission) | Low | OPEN |
| Handbook: if the cursor's commit disappears, deletions since then are missed | Low | OPEN, logged and documented |
| One connector per type per tenant (type = document source) | Low | OPEN, documented |
| Users removed from the dataset aren't disabled in Postgres or Keycloak | Low | OPEN |
| Group-in-group cycles aren't prevented (only self-membership) | Low | OPEN for M2 |
| Each running sync holds one DB connection for its lock | Low | Documented |

## M2 — Real connectors

The original outline listed "identity and permission model" as M2; the milestone as briefed covered
real connectors plus the identity and permission sync they need, so the tracker follows that.

### Completed work

- Framework (extended, not rewritten): incremental and reconcile modes with mark-and-sweep
  deletions; typed errors (rate-limited with Retry-After, auth, transient, permanent) with jittered
  backoff; permission-only updates by observation time; quarantine for unknown permissions
  (code + DB constraint); identity batches; webhook hints; run history; Micrometer metrics.
- Migration V7: `source_identity`, `source_membership`, document permission state, connector auth
  state and reconcile interval, `sync_run`, `webhook_event`, `oauth_state`.
- ACL principals `i:` (source account) and `s:` (source group); `Grants` intersection for "and" rules.
- Source identities and mapping (exact id, verified email, locked manual mapping; one account per
  source per user).
- OAuth 2.0 authorization-code flow with encrypted tokens, refresh, Atlassian token rotation,
  `reauthorization_required`.
- Connectors: Google Drive (Changes API, permissions.list, export, size limits), Confluence (CQL,
  space permissions, inherited restrictions), Jira (enhanced JQL, permission schemes, roles,
  security levels, restricted comments omitted), Slack (users, channels, members, history, threads,
  private channels opt-in).
- Webhooks: Slack (signing secret, 5-min replay window), Jira/Confluence (X-Hub-Signature);
  deduplicated, payload not stored.
- Admin API behind Keycloak (`teambrain-admin`); create/patch/secrets/test/authorize/sync/reconcile/
  runs/delete; identities and manual mapping. `make seed` provisions the admin client.
- Make: `admin-token`, `connectors-test`, `connectors-check`, `test-live-connectors`.
- Docs: [connector guides](connectors/README.md), [identities and permissions](architecture/identity-and-permissions.md),
  [ADR 0003](adr/0003-source-permissions-and-admin-auth.md), [connector runbook](runbooks/connectors.md),
  updated architecture, README, CI docs.

### Verification results (2026-11-28, macOS / Apple Silicon)

| Check | Result |
|-------|--------|
| `make test`: 171 Java tests (incl. Modulith, Testcontainers) + 19 Python | PASS |
| Google Drive (fake API): OAuth + single-use state, every sharing shape, quarantine + release, incremental edits/revocations/deletions, rate limits (429 and 403 quota), token refresh, revoked refresh → reauthorize, cursor resume after failure, expired change token, reconcile sweep, listing/changes scope | PASS (12) |
| Confluence (fake API): space principals, inherited restriction intersection, space roles narrow, unreadable restrictions quarantine, no-op/edits, restriction change via signed webhook, reconcile catches drift + deletion, deletion webhook, membership change, signature/dedupe, connection test | PASS (10) |
| Jira (fake API): Browse holders incl. roles/reporter/application role, security level intersection, unreadable scheme quarantine, opt-in tenant-wide app role, no-op/updates, deletion webhook + reconcile, rate limits, group memberships | PASS (8) |
| Slack (fake API): public-only default, private opt-in never workspace-wide, workspace group excludes guests/bots/deactivated, membership/deactivation propagate, no-op/edits/new replies, signed deletion webhook, forged/stale webhook rejected, bot removed → channel dropped, reconcile sweep, rate limits, OAuth install | PASS (11) |
| Identity mapping: verified email only, never names, duplicates left unmapped, email change unmaps, exact source id, locked manual mapping, nested groups, unknown group → nobody, sweep | PASS (11) |
| Engine: permission-only update, quarantine release, failed reconcile sweeps nothing + resumes same run, auth failure, Retry-After honoured, run history | PASS |
| Mutation testing: 11 deliberate permission/security bugs injected into production code | 11/11 caught (2 needed new tests, added) |
| Real Keycloak: admin API 401 without/with forged token, 200 with `make admin-token` | PASS |
| Real Slack API with an invalid token: classified as auth error, not retried, `reauthorization_required`, no secret in logs | PASS |
| Real Google: authorize URL generated; flow not completed (no Google project) | NOT TESTED |
| Live sync against real Drive/Confluence/Jira/Slack accounts (`make test-live-connectors`) | NOT TESTED: no credentials; 4 tests report SKIPPED |
| Deletion latency measured (fakes): webhook → tombstone 31 ms; incremental Drive sync applying a deletion 7 ms | PASS (measured) |
| 5-minute deletion target | Drive: ≤ ~3 min by polling (2 min interval + 1 min tick + sync). Slack/Jira/Confluence: seconds **with webhooks**; without webhooks only at reconcile (Jira/Confluence 30 min, Slack 6 h) — **not met without webhooks** |
| Kayzen + handbook re-ingest under M2 code; `make seed` idempotent; `infra-check` 29/29 | PASS |
| actionlint; compose config; 111 doc links | PASS |

### Audit findings

| Finding | Severity | Status |
|---------|----------|--------|
| Jira computed intersected ACLs before reading group members (first sync → nobody, then flip) | High | FIXED (members read live per run) |
| Security config broke `seed`/`ingest` (no web server) | High | FIXED (servlet-only) |
| Drive `user` corpus: change feed included shared-drive files the listing didn't → reconcile flapping | Medium | FIXED + test |
| PATCH rejected bodies without optional boolean flags (Jackson 3 primitives) | Medium | FIXED |
| Confluence hints ignored non-numeric ids | Low | FIXED |
| Manual mapping onto a user locked elsewhere → 500 | Low | FIXED (400) |
| No read path enforces ACLs yet | — | OPEN: M3 |
| Google group membership not synced → group-shared Drive files readable by nobody | Medium (availability) | OPEN, documented |
| Intersected ACLs (Confluence restrictions, Jira security levels) refresh on re-read, so a group removal can take up to the reconcile interval for those items | Medium (security latency) | OPEN, documented |
| Deletion target not met without webhooks for Slack/Jira/Confluence | Medium | OPEN, documented |
| Provider behaviour verified against fakes built from the published API specs, not live accounts | Warning | OPEN: run `make test-live-connectors` |
| Webhook endpoint has no rate limiting; tokens' audience isn't checked (role is) | Low | OPEN |
| No PKCE (confidential clients only) | Low | OPEN |
| Identities of a removed connector's source remain (grant nothing) | Low | OPEN |

## M3 — Permissions you can prove (v0.3)

Built on the M2 identities and ACLs; nothing was duplicated (the existing `Principal`/`Acl`,
`source_identity`, `document.acl` and event machinery were extended).

### Completed work

| Stage | Result |
|-------|--------|
| A Review | M1/M2 inspected; plan: rules in `permissions`, the read gate in `documents` (only module allowed to read documents), source checks behind an interface implemented by `connectors` |
| B Principals | `Principal.normalize/isValid/belongsTo/isGroup`; tenant in every principal; `Acl` normalizes |
| C Identity | ambiguity rule (same verified email twice → nobody), Atlassian `customer`/`app` emails unverified, remap after import, `AccessChange` events on every link/unlink/status/membership change, audit trail |
| D Groups | one recursive SQL statement (`Users.access`): group tree + nested groups + source groups, `UNION` (cycle-safe), only active groups and accounts |
| E ACLs | OR semantics documented; atomic updates; narrower ACLs always apply; V8 `jsonb_ops` GIN index for `?|`; `connector_one_per_type` |
| F principalsOf | `AccessPrincipals.principalsOf/groupsOf/compute`; immutable, sorted |
| G Cache | Redis, 5 min TTL, per tenant+user, generation counters (no stale write-back), fallback to PostgreSQL, retry of failed invalidations; `TenantStatusChanged`, `UserStatusChanged` |
| H Early filter | `DocumentAccess.visibleDocuments`: ACL test in SQL, tenant-scoped, no deleted/quarantined |
| I Late check | `DocumentAccess.canRead` + `AccessPolicy`: freshness (10 min), source check (200 ms, 32 concurrent), source answer can only narrow; Drive/Confluence/Jira/Slack `currentPermissions` |
| J Oracle | `PermissionOracle` (independent) and the Kayzen `truth.json` |
| K Targeted tests | principals, policy, resolution, identity, cache, document access, source checks, admin API, architecture |
| L Property tests | jqwik leak suite, fixed seed + random seed |
| M Freshness / performance | `RevocationFreshnessTests`, `PrincipalPerformanceTests` |
| N Observability | `teambrain.permissions.*` metrics, `teambrain.security` log, `audit_event` |
| O Admin | `/api/v1/admin/permissions/**`, `/users/{id}/status`, `/tenants/{slug}/status`, `/audit` |
| P CI + docs | Kayzen data generated in CI, leak suite gates the build, perf report; docs below |
| Q–R Audit + fixes | below |

Also fixed while testing: the scheduler started every due connector at once and could exhaust the
connection pool (each sync holds one for its lock): now `max-concurrent-syncs` (4); `@Async` work
(Kafka externalization) ran on the single scheduler thread: now its own executor.

### M3 measured results

All measured on 2026-11-28, macOS (Apple Silicon, 16 CPUs), local Docker, Testcontainers
PostgreSQL 17 + Redis 8, fake source APIs. **No live Google/Atlassian/Slack account was used.**

| Check | Result |
|-------|--------|
| `make test`: 266 Java tests + 19 Python | PASS |
| Leak suite (jqwik): 115 worlds (≈60 with group cycles), ≈335 random changes, ≈19,200 user×document checks (≈2,400 grants), plus cross-tenant user refs | **0 leaks, 0 wrong denials**; fixed seed `20261128` + one random seed per run (printed) |
| Kayzen truth oracle: 200 users × 2,000 objects (early filter, 400,000 pairs) + 10,000 sampled late checks | **0 mismatches** |
| Targeted suites (nested groups, cycles, identity, ACLs, cache, private channels, late check, admin API, architecture) | PASS |
| Revocation, 20 runs each: Drive share removed → incremental sync | p50 8–10 ms, p95 9–13 ms, max ≤ 14 ms; 20/20 |
| … Drive share removed, stale document → late check asks Drive | p50 3–5 ms, p95 5–6 ms; 20/20 |
| … Slack private channel member removed → sync | p50 56–66 ms, p95 63–144 ms; 20/20 |
| … TeamBrain group membership removed → import | p50 14–21 ms, p95 18–28 ms; 20/20 |
| … user disabled | p50 3–4 ms, p95 4–6 ms; 20/20 |
| Revocation end to end with real scheduling | **not measured**: add the polling delay (Slack/Drive file changes ≤ 2 min interval + 1 min tick; Confluence/Jira reconcile 30 min unless webhooks or the late check catch it). 5-minute target: met for TeamBrain-side changes and for Slack/Drive via sync or the late check; **not verified against live sources** |
| principalsOf, 2,000 users / 400 groups / 3 sources / 20,000 docs, 1,000 users each | cached p95 **0.48–0.69 ms** (target < 5), uncached p95 **2.51–5.02 ms** (target < 50), DB-only p95 1.25–1.62 ms (two runs, before and after the audit fixes) |
| visibleDocuments (same data, limit 50) | p95 1.6–2.1 ms (no filter), 1.4–1.8 ms (title filter) |
| End to end on the local stack (app on 18081, real Keycloak/Postgres/Redis, Kayzen data) | 401 without token; nested group principals; grants/denials match ACLs; Redis stopped → same decisions from PostgreSQL; disable → `USER_DISABLED` and audited; no token in logs; smoke checks PASS |
| Mutation testing: 12 permission bugs injected into production code (skip nested TeamBrain / source groups, keep disabled users, count inactive accounts, show deleted docs, drop the tenant filter, ignore deletion, ignore staleness, no cache invalidation, map unverified emails, prefix ACL match, accept another user's cache entry) | **12/12 caught** by the permission suites on the final code (the leak suite alone: 11; the forged cache entry needs the targeted test) |
| Live permission checks (`make test-live-connectors`) | NOT TESTED: no credentials |

### Independent audit (fresh reviewer, read-only) and outcome

| # | Finding | Severity | Status |
|---|---------|----------|--------|
| 1 | Slack: making a public channel private left old threads with the workspace principal while the connector still vouched for them | High | FIXED: ACL = channel group only; a public channel's group contains `workspace`; regression test |
| 2 | Drive vouched for all files after incremental runs, but inherited/shared-drive sharing changes may not appear per file | High | FIXED: Drive no longer vouches; files are fresh only when re-read or after reconcile, else checked at Drive |
| 3 | Two connectors of one type in a tenant would share source groups | High (config) | FIXED: unique index (the service already refused it) |
| 4 | A run with a rejected document still vouched for all permissions | Medium | FIXED + test |
| 5 | A resumed reconcile vouched as of the resume, not the pass start | Medium | FIXED (uses the run's first start) |
| 6 | Tenant suspension had no invalidation path | Medium | FIXED: `PUT /admin/tenants/{slug}/status` + `TenantStatusChanged`; SQL edits documented as TTL-bounded |
| 7 | Admin "visible documents" returned titles (Slack titles are message text) | Medium | FIXED: ids only |
| 8 | Late check re-reads the ACL, not group memberships | Medium | OPEN, documented (bounded by the connector's sync interval) |
| 9 | A narrowing read before a late-check refresh could be dropped by observation time | Medium/Low | FIXED: narrower ACLs always apply; test |
| 10 | Duplicate verified emails: first account won; Atlassian customer emails counted as verified | Low | FIXED: both unmapped (order-independent; oracle updated); only `atlassian` accounts verified |
| 11 | Import changing an email didn't re-map accounts | Low | FIXED: import re-applies mapping; test |
| 12 | Generation keys had a TTL | Low | FIXED: no TTL (local Redis is also `noeviction`) |
| 13 | Failed invalidation: other instances may serve ≤ 5 min | Low | OPEN, documented |
| 14 | Concurrency slot released on timeout while the source call continued | Low | FIXED: held until the call ends |
| 15 | Source ACL stored without a tenant check in `Documents` | Low | FIXED (`requireTenant`) |
| 16 | `teambrain-admin` is global across tenants | Info | OPEN by design (ADR 0003), documented |
| 17 | A log line could include principal values | Info | FIXED |
| 18 | `t:<tenant>:all` covers users without an account at that source | Info | Accepted, documented |
| 19 | `chunk.acl` not maintained yet; `.jqwik-database` not ignored | Info | `.gitignore` fixed; chunk ACLs are M4 work |

Classification summary: PASS: fail-closed decisions, tenant isolation, recursion, cache race, ACL
atomicity, admin auth, oracle independence, CI gating. WARNING: findings 8, 13, 16, 18. NOT TESTED:
live sources (Drive inherited-permission behaviour, Confluence/Jira source-check latency vs 200 ms),
multi-instance cache behaviour.

### Warnings / not done

- No live verification with Google/Atlassian/Slack; all provider behaviour is from fakes built on
  the published API specs.
- Confluence and Jira source checks make several API calls; against real Atlassian they will often
  exceed 200 ms and deny (availability, not security). Webhooks or a shorter reconcile keep those
  documents fresh.
- Drive group members aren't synced (since M2): group-shared Drive files are readable by nobody.

## M4 — Search, AI answers, evaluation & MVP (v0.4)

Built on M3's read gate: every new read goes through `documents` and the same principals, ACL
filter and late check. Decisions: [ADR 0005](adr/0005-indexing-search-answers.md). Architecture:
[search-and-answers.md](architecture/search-and-answers.md), [frontend.md](architecture/frontend.md),
[evaluation.md](architecture/evaluation.md).

### Completed work

| Area | Result |
|------|--------|
| Indexing | `document_index` queue fed by `DocumentChanged`; states pending → processing → indexed / failed (dead letter after 5 attempts, backoff); deletes remove chunks; version guard and row lock; catch-up on start; admin status / reindex / retry |
| Extraction | Tika 3.2: text, Markdown, HTML, PDF, DOCX, XLSX, CSV, JSON; headings kept as Markdown; 25 MB / 2M-char / 60 s limits, 2 parser threads; images, media, archives title-only |
| Chunking | heading-aware, 1,200-char target, 200 overlap, stable keys, heading path; linear-time |
| Embeddings | provider interface: Ollama (nomic-embed-text, 768), OpenAI-compatible, hashing (tests only), none; batched, throttled, dimension-checked; 2 s query deadline + circuit breaker |
| Storage | V9: `chunk` with `vector(768)` HNSW + weighted `search_tsv` GIN; no ACL copy (joined live) |
| Search | keyword (OR terms, ts_rank_cd) + vector (HNSW-first, exact fallback) in parallel, RRF, document grouping, lexical reranker, late check per result, highlighted snippets, filters, facets, suggestions, preview; keyword-only when embeddings are down |
| Answers | grounded on ≤ 8 readable passages, random-boundary prompt, injection guard + output scrub, citation validation, honest insufficient-evidence reply, conversations (follow-ups), feedback, SSE streaming of checked sentences, revocation hides old answers (V10 evidence ids), 90-day retention |
| API | `/api/v1/me`, search, suggest, filters, documents, answers (+stream), conversations, citations, feedback; OpenAPI contract in `docs/api`; per-user rate limits |
| Identity | tenant from the token's `tenant` claim (Keycloak user-profile attribute, admin-only), user from `sub`, client from `azp` |
| Web | React 19 / Vite / TanStack Query / Tailwind / Zod; Keycloak PKCE sign-in, search, ask, citations, preview, feedback, profile; accessible, light/dark |
| Evaluation | 39-question dataset across 2 tenants with permission, isolation and injection cases; retrieval, answer and security metrics; deterministic CI gate + live run |
| Ops | metrics (`teambrain.search`, `teambrain.answers`, `teambrain.indexing.*`, `teambrain.embeddings.*`), runbook, Makefile targets, CI web job and evaluation gate |

### M4 measured results

Measured on 2026-11-28, macOS (Apple Silicon, 16 CPUs), local Docker, Ollama local models.

| Check | Result |
|-------|--------|
| `./gradlew test` (Java, Testcontainers) | **324 tests, 0 failed** |
| Kayzen Python tests | 19 passed |
| Web: typecheck, lint, Vitest (4), production build | PASS |
| Playwright E2E on the real stack (Keycloak, Postgres, Ollama qwen3-coder:30b): sign in → search → preview → ask → open citation → feedback → sign out; HR-only content invisible to engineering and visible to HR; unreadable document URL | **3/3 passed** |
| Deterministic evaluation (CI gate) | hybrid Recall@10 1.0, MRR 0.939; abstention 1.0; citation precision 0.913; **security metrics all 0** |
| Live evaluation (nomic-embed-text + qwen3-coder:30b) | hybrid Recall@10 1.0, MRR 0.957, nDCG 0.96; correctness 30/30; citation precision 0.829; groundedness 0.792; abstention 9/9; **security metrics all 0**; search p50/p95 88/157 ms; answer 1.6/3.6 s |
| Indexing the local Kayzen + handbook corpus (6,201 docs) | 61,576 chunks in 69 s (~90 docs/s); embeddings ~141 chunks/s |
| Live API search (61,576 chunks, real embeddings) | p50/p95 298/399–438 ms (from 555/702 before the HNSW-first query) |
| Search performance test (20k docs / 40k chunks) | hybrid page p50/p95 127/172 ms; keyword 82/90; vector 89/96 ([m4-performance.md](reports/m4-performance.md)) |
| actionlint, `make infra-check`, doc link check, secret scan | PASS |
| Hosted models (OpenAI-compatible providers) | NOT TESTED |
| Live Google/Atlassian/Slack | NOT TESTED (fakes) |

### Independent audit and outcome

Full table: [reports/m4-security.md](reports/m4-security.md). 1 High (chunker regex DoS), 7 Medium,
7 Low, 4 Info. All High and Medium fixed (M2 mitigated: bounded parser threads), each with a
regression test; all Low fixed or improved (L3 injection heuristic remains a heuristic).

### Warnings / not done

- Citation precision with the live model is 0.83: it sometimes over-cites (one question cited 8
  passages). The validator removes invalid citations, not irrelevant valid ones.
- Search on the full local corpus is ~300 ms p50 with 61k chunks, above the 200 ms the keyword path
  alone achieves; most is the vector leg and fusion of 50+50 candidates.
- `teambrain-dev` (password grant) is accepted by default for local tooling; production must set
  `TEAMBRAIN_USER_CLIENTS=teambrain-web`.
- No hosted-model or live-source verification; Python workers deferred (ADR 0005).

## Quality pass (2026-11-28)

Test → fix → retest across M1–M4 on the local stack, with a second live tenant (Globex). 20 defects
fixed (1 P1, 13 P2, 6 P3), each with a test or a live re-check; 332 backend tests, 5/5 browser
tests, live answer citation precision 0.83 → 1.0. Details: [reports/quality-pass-2026-11-28.md](reports/quality-pass-2026-11-28.md).

## Product rework (2026-11-29)

The M4 app worked but didn't feel like the product: no admin experience, a dashboard-like
employee UI, and demo data that couldn't answer real questions. Corrected without starting M5:

- **Employee app** rebuilt as a ChatGPT-style chat: collapsible sidebar with history (search,
  rename, delete), centered composer (Enter/Shift+Enter, stop), Markdown answers with citation
  chips and grouped source chips, previews, feedback. See [frontend.md](architecture/frontend.md).
- **Workspace admin** (`/admin`, Keycloak role `teambrain-workspace-admin`, own tenant only):
  overview from live data, connections (status, sync now, reconnect, pause, disconnect, connect
  dialog with real OAuth hand-off; GitHub "coming soon"), users and groups.
- **Demo content**: 16 curated, consistent Kayzen documents/tickets/threads (roadmap, mobile launch
  decision and blockers, restricted pricing decision, leave policy, updates, runbooks), labelled
  Demo everywhere; the GitLab handbook no longer mixes into Kayzen (opt-in `INCLUDE_HANDBOOK=true`).
- Verified: 340 backend tests, 10 web unit tests, 8/8 Playwright journeys (employee chat, rename/
  delete, stop, search paging, HR restriction, unreadable URL, second tenant, admin), evaluation
  gate; the brief's questions answered from the right sources, the pricing decision withheld from
  engineering and answered for sales.

## M6 (part 1, first filed as "M5") — Knowledge graph & expert finder

Built on the M3 read gate and M4 indexing; storage decision in [ADR 0006](adr/0006-knowledge-graph-storage.md),
design in [knowledge-graph.md](architecture/knowledge-graph.md).

- **Graph** in PostgreSQL (V12): tenant-scoped entities (person, team, project, service, technology,
  topic, decision), aliases, typed relationships and evidence (document, passage, snippet, kind,
  weight, extractor version). Persons and teams come from the identity directory only.
- **Extraction** (rules-v1, deterministic): owners, assignees, reporters, authors, decision sections,
  chat speakers (sample-data and real Slack formats), technology vocabulary, "Project X" and service
  names; first names shared by two people stay unresolved. A worker processes indexed documents
  idempotently (replace a document's evidence, collect orphans), with retries and admin reprocess.
- **Permissions**: a fact is only as visible as its evidence; every read joins evidence to the
  user's readable documents, so revocation and deletion apply immediately; tenant from the token.
- **Expert Finder** (`/api/v1/experts`, People page, chat): transparent weights, labels strong /
  good / limited ("strong" needs direct evidence in two separate documents), honest "not enough
  evidence"; the most specific thing in the question wins over broad topics.
- **Chat**: people questions get expert cards plus an answer citing the experts' evidence; questions
  naming a project, service or technology get graph evidence added to normal retrieval.
- **Data**: 26 curated engineering items per demo company (Kafka, Atlas, payments, CDP, CRM, a
  leadership-only Project Nimbus, an RCA, a decision, an outdated RabbitMQ note), ground truth in
  `graph_truth.json`, `kayzen_gen export` and a real Slack / Google Drive guide
  ([real-connectors-m5.md](testing/real-connectors-m5.md)).
- Verified 2026-11-29: 378 backend tests (incl. graph truth tests against the generated company),
  47 generator tests, 12 web unit tests, 15/15 browser journeys (7 for M5), evaluation security 0.
  Measured: extraction ~627 docs/s; expert search p50 20 ms / p95 154 ms; entity detail p95 8 ms.

## Answer quality pass with real Slack (2026-11-29)

Tested with the user's own Slack workspace (30 channels, 251 threads) and broad scenario sets.

- **Slack**: synced nothing because the app was in no channel, while showing "Connected". Now joins
  public channels itself (`channels:join`, never re-joining after a removal) and says "Reconnect
  needed" with the reason when it can't. Real users map to Slack accounts by verified email via
  `kayzen/local-people.json`.
- **Answers**: typo tolerance as a fallback ("levae polcy"), instruction words and recency intent
  ("summarize the latest team updates"), team questions through the graph, unsupported figures
  dropped, citation and formatting clean-ups, fewer and stronger expert cards. Two regressions found
  by the evaluation (spelling corrections in semantic search; trailing citations dropped) were fixed
  before release.
- Evaluation (2 live runs): correctness 30/30, citation precision 1.0, security 0.
- Known limit: one name used for two different things across sources (the demo "Atlas" event
  platform vs. the Slack "Atlas search") is still blended by the model.

## M6 — Knowledge graph, expert discovery, agents & approved actions (v0.6)

Built 2026-11-29 on the graph above. Design: [agents.md](architecture/agents.md),
[knowledge-graph.md](architecture/knowledge-graph.md), [ADR 0007](adr/0007-agents-and-approved-actions.md).
Full report with measurements: [reports/m6-implementation.md](reports/m6-implementation.md).

### Audit first

Before M6 work the repository was audited and re-verified (388 backend tests, 12 web unit tests,
48 generator tests passing; the running app with 2,188 Kayzen documents indexed and embedded).
Findings: M1–M5 working; the knowledge graph existed but was labelled M5 and lacked incidents and
graph exploration; `agents` was an empty module; no approved actions; no agent audit or admin view.

### What was built

- **Graph**: `INCIDENT` entities from RCAs, incident tickets and threads (shared `incident` label),
  `RESOLVED` (incident lead, assignee, "Fix implemented by"), incidents affect projects/services and
  involve technologies/topics; extractor `rules-v2`. Neighbourhood endpoint
  (`/graph/entities/{id}/graph`, 1–2 hops, ≤ 60 nodes, readable evidence only, mentions excluded).
  Web: `/graph` explore page (search, kind filter), Connections map on entity pages.
- **Agents** (`agents` module, V14): deterministic planner (intent → tool calls), tool registry with
  10 tools (9 read, 1 propose) running as the user, per-tool timeout, read-only retry, tool-call and
  tool-phase limits, concurrency limit, rate limit, cancellation (flag + interrupt, API and Stop
  button), step log with content-free summaries, audit events. Tool results feed the existing answer
  pipeline (`AnswerService.Gathered`): same fences, injection guard, citation validation, storage,
  revocation. Chat now streams through the agent (`/agent/tasks/stream`) with concise activity
  lines; plain questions take the unchanged M5 path.
- **Approved actions**: `agent_action` lifecycle awaiting_approval → approved → executing →
  completed / failed, plus rejected, cancelled, expired; approval bound to the payload's SHA-256 and
  to the requester (or their workspace admin); guarded updates make execution at-most-once (six
  concurrent approvals → one execution); strict payload validation; **simulated** executors for
  `create_jira_issue` and `draft_slack_message`, labelled as such everywhere. Action cards in chat
  show the full payload, reason, impact, evidence; Approve / Edit (new hash) / Reject.
- **Audit**: 14 agent/action events in `audit_event` (ids, statuses, hashes, counts, durations);
  `GET /workspace/audit`, `GET /workspace/agents`; Admin → Activity page.
- **Demo data**: Workflow Engine (Platform), Reporting Pipeline (Data) with a delay status note and
  blockers, Checkout API outage RCA/ticket/thread, Identity Platform (Security), an HR-only hiring
  plan naming engineers (Project Falcon), a runbook mirror with instructions aimed at agents;
  `graph_truth.json` (renamed from `m5_truth.json`) extended with incidents, delays, restricted HR
  and injection cases. 57 curated items.

### Verified (2026-11-29)

- Backend: full suite (see the final report for the count), including `PlannerTests`, `AgentTests`
  (investigation, incident, plain question, injection, restricted HR data, tenant isolation,
  proposal-only-when-asked, cancellation), `ActionTests` (approve/execute simulated, edit invalidates,
  invalid payloads, requester/admin only, at-most-once under concurrency, reject/cancel/expire),
  `AgentApiTests` (HTTP contract, SSE, admin audit), graph exploration and incident extraction,
  Kayzen truth tests against the regenerated dataset.
- Web: typecheck, lint, 18 unit tests (action card approval/edit, activity list, graph map).
- Browser: `apps/web/e2e/agent.spec.ts` (investigation activity, stop, Jira proposal → approve
  (simulated) → reopen, Slack draft reject, injection, HR-only hiring plan hidden/visible, graph
  exploration, admin activity). Results in the final report.

### Known limits

- Tool selection is rule-based; requests outside the patterns are plain questions.
- Action execution is simulated only (connectors are read-only); `action-mode` refuses other values.
- Running tasks are tracked per instance; cross-instance cancel goes through the database flag.
- Live sources and hosted models still untested here.

## Release readiness (M1–M6 hardening) — 2026-11-30

Audit of the whole repository (security, connectors and jobs, AI layer, frontend, configuration and
database), then fixes, regression, staging rehearsal and documentation. Report:
[reports/release-readiness.md](reports/release-readiness.md). Recommendation: **ready for staging**.

- Fixed: 1 P0 (connector reconnect lost documents), 11 P1 (action payload leak, SSRF, ungrounded
  sentences, unbounded prompts, unrequested proposals, sync and credential retry loops, unbounded
  async work, dev defaults in deployments, retention), and the P2s listed in the report, including
  a search throughput cap (18.7 → 315 req/s at 25 concurrent users).
- Added: container images, `infra/deploy` (Caddy TLS, Keycloak production mode), backup/restore/smoke
  scripts, `prod` profile with guard, request ids, JSON logs, Prometheus metrics, AI usage tracking,
  the Kayzen product evaluation (`KayzenEvaluationTests`), a load test, operations/security/product docs.
- Tests: backend 458 (from 417), web 39 (from 18), generator 48, e2e 23/23, both evaluation gates.
- Blocked: live connector accounts. Limitations: simulated actions, rule-based planner.

## Real-company readiness — 2026-12-05

Eleven gaps found when planning to connect a real organisation, fixed with tests; design in
[ADR 0008](adr/0008-real-company-readiness.md), operator guide in
[operations/connecting-your-company.md](operations/connecting-your-company.md).

| # | Gap | Fix | Tests |
|---|---|---|---|
| 1 | No way to load a real company's people | Workspace directory import (CSV/JSON) and opt-in just-in-time accounts (`TEAMBRAIN_AUTO_PROVISION`) | `DirectoryAndProvisioningTests` (7) |
| 2 | Live accounts unverified | Live tests extended: source-check timings, Drive groups, one real Jira issue + duplicate guard (opt-in) | `LiveConnectorTests` (not run: no accounts) |
| 3 | No counting/aggregation | `CountDocuments` tool + `COUNT` intent; exact, permission-checked counts written without a model | `CountTests` (6), `CountParserTests` |
| 4 | Confluence/Jira late checks time out | Per-source timeouts, parallel page checks, background completion | `LateCheckLatencyTests` (4) |
| 5 | Drive group shares grant nobody | Optional Admin Directory group members (`syncGroupMembers`) | `DriveGroupMembershipTests` (4) |
| 6 | Scanned PDFs/images unread | Tesseract OCR via Tika (core image has it) | `OcrExtractionTests` (3, real Tesseract) |
| 7 | Answers read ≤ 8 passages | `SUMMARIZE` intent: 40 passages in validated batches | `SummaryTests` (3) |
| 8 | English only | `paraphrase-multilingual` embeddings by configuration; answer-language rule | `MultilingualConfigTests` |
| 9 | Rule-only planner | Opt-in model planner over read-only tools | `ModelPlannerTests` (5) |
| 10 | Actions simulated only | `action-mode: live` creates approved Jira issues, duplicate-guarded | `LiveActionTests` (5) |
| 11 | One connector per type | Per-connector source keys (V17) | `MultipleConnectorsTests` (2) |

Measured: the multilingual model separates a Hindi/Spanish query from unrelated text (0.41–0.50 vs 0.14 cosine);
`nomic-embed-text` doesn't (0.35–0.45 vs 0.41).

## Observability — 2026-12-05

Request tracing down to each model call, in the product and in standard tools; design in
[ADR 0009](adr/0009-request-tracing.md), operations in [operations/monitoring.md](operations/monitoring.md).

| Area | What | Tests |
|---|---|---|
| Tracing | Micrometer Tracing over OpenTelemetry; spans for answer, retrieval, search, query embedding, permission checks, source checks, every `llm call` (model, purpose, tokens, time to first token, outcome), model HTTP attempts, agent runs/plans/tools, summaries, counts, live Jira, directory import | `TracesTests` (5, real OTel SDK) |
| Admin → Requests | `trace_span` (V18) per workspace, 7 days; list with filters and 24 h stats by model; waterfall per request | `RequestTracesTests` (4); web `lib/traces.test.ts` |
| Metrics | `teambrain.llm.call` / `first_token` histograms; extractions (OCR), provisioning, directory imports, live actions, trace store | full suite |
| Stack | `make observability-up`: Prometheus (12 alert rules), Tempo, Grafana dashboard (24 panels, exemplars → traces) | `promtool check rules` |
| Fix | `ai_usage` refused `summary`/`planner` usage rows (tokens of summaries and the model planner weren't recorded) | V18 |
| Coverage | Agent runs, model planner, summaries (`AgentTracesTests` 3, with a fake LLM); live Jira step and metrics (`LiveActionTests`); provisioning and directory metrics and trace (`DirectoryAndProvisioningTests`); store limits, exclusion, retention, on/off (`TraceStoreTests` 2, `ObservabilityConfigurationTests`, `RequestTracesTests` 5); dashboard histograms (`DashboardMetricsTests`); alert rules (`alerts.test.yml`, 7 cases); browser `admin.spec.ts` | 524 backend, 24/24 e2e, staging smoke + e2e |
| Found by those tests | action execution lost its trace on the executor thread (fixed: `execute action` step, wrapped); search and source-check timers had no histogram buckets, so two dashboard panels could never draw (fixed) | |

## M7–M8

Not started.
