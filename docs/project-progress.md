# Project Progress

- **Current milestone:** M1 — Foundation (**complete with warnings**)
- **Current stage:** M1-J done. Next: M2 (not started)
- **Last updated:** 2026-11-28

Status values: `NOT STARTED` · `IN PROGRESS` · `DONE` · `BLOCKED`

> The milestone titles and stage breakdown below beyond M1-A are a provisional
> outline. Reconcile them with the project plan and update this file if they differ.

## Milestones

| # | Milestone | Scope (summary) | Status |
|---|-----------|-----------------|--------|
| M1 | Foundation | Repository, infrastructure, core app, schema, Acme data, Keycloak, connectors, CI | DONE (with warnings) |
| M2 | Identity and permission model | Keycloak integration, principals, ACL model, authorization API | NOT STARTED |
| M3 | Ingestion and connectors | Acme synthetic data, document model, first connectors with permission sync | NOT STARTED |
| M4 | Indexing and permission-aware search | Python parsing/embedding workers, pgvector + full-text hybrid search, people search | NOT STARTED |
| M5 | Grounded answers | Spring AI answer generation with citations, reranking | NOT STARTED |
| M6 | Web and admin apps | React + TypeScript end-user and admin front ends | NOT STARTED |
| M7 | Agents, Slack and MCP | Approved actions, Slack bot, MCP server | NOT STARTED |
| M8 | Evaluation, hardening and demo deployment | Eval suite incl. permission-leak tests, sensitive-data handling, AWS demo | NOT STARTED |

## M1 stages

| Stage | Description | Status |
|-------|-------------|--------|
| M1-A | Repository foundation | DONE |
| M1-B | Local infrastructure with Docker Compose: PostgreSQL/pgvector, Redis, Kafka, SeaweedFS | DONE |
| M1-C | Spring Boot core foundation and Spring Modulith module boundaries | DONE |
| M1-D | Database schema and Flyway migrations | DONE |
| M1-E | Acme Retail deterministic data generator | DONE |
| M1-F | Keycloak realm and identity seed (`make seed`) | DONE |
| M1-G | Connector framework: SPI, sync engine, version guard, S3, events, scheduler, locks, admin API | DONE |
| M1-H | Acme connector | DONE |
| M1-I | GitLab handbook connector | DONE |
| M1-J | CI, integration tests, docs, audit | DONE |

## M1-A — Repository foundation

### Completed work

- Repository layout with placeholder READMEs: `apps/`, `workers/`, `acme/`, `infra/`,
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
- **E:** `acme/acme_gen` (Python, Faker 40.63.0 pinned, `en_IN`): 200 employees, 12 nested
  teams + 2 groups, 2,000 objects (900 documents, 660 tickets, 440 chats, 5 deleted at source),
  planted cases, `truth.json`; deterministic CLI with safe overwrite ([acme/README.md](../acme/README.md)).
- **F:** Keycloak 26.8.2 in Compose (realm file, `teambrain-web` PKCE client with groups claim);
  `make seed` loads Postgres (Java task) and Keycloak (partial import, same user ids), then
  cross-verifies ([infra/keycloak/README.md](../infra/keycloak/README.md)).
- **G:** connector SPI, `SyncEngine` (per-page cursor, retries, cancellation, sanitised errors),
  version-guarded `Documents` store, S3 `ObjectStore`, `DocumentChanged` → Kafka
  `connector.changes` via the Modulith outbox, scheduler (5 min default) with Postgres advisory
  locks, AES-256-GCM connector secrets, admin API ([connectors.md](architecture/connectors.md),
  [ADR 0002](adr/0002-connector-sync-model.md)).
- **H:** Acme connector (JSONL, fingerprint + offset cursor, ACL mapping, deletions).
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
| `make seed`: 200 users / 14 groups / 222 memberships in Postgres **and** Keycloak; `acme-verify` agrees on ids, nesting, every membership | PASS |
| `make seed` again: 0 added / 0 removed, Keycloak 210 overwritten, same counts | PASS (idempotent) |
| Sync engine: paging, cursor resume, retries + limit, non-retryable failure, rejected docs, secrets masked | PASS (11) |
| Advisory lock: second holder refused, incl. another DB session; two live app instances never synced the same connector concurrently | PASS |
| Kafka: events on `connector.changes`, key = tenant:source:externalId, same partition, outbox completed | PASS |
| Admin API over HTTP: 201/400/404/409/202, no secret values in responses | PASS (6 tests + live curl) |
| Acme connector tests (first sync, no-op, update, ACL change, delete, stale, resume, missing data) | PASS (6) |
| Handbook connector tests on temporary git repos (no network) | PASS (7) |
| `make ingest` (real data): Acme 1,995 created + 5 tombstones; handbook 4,206 created; 6,201 Kafka messages, 0 unsent | PASS |
| `make ingest` again: both connectors `pages=1`, all counters 0, no new Kafka messages | PASS |
| Every live document has a non-empty ACL and an object in SeaweedFS; HR doc ACL `["g:acme:hr"]`; handbook ACL `["t:acme:all"]` | PASS |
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

## M2–M8

Not started. Completed work, pending work, and verification results will be added
when each milestone begins.
