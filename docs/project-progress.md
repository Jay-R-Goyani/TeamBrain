# Project Progress

- **Current milestone:** M1 — Foundation
- **Current stage:** M1-C — Core application foundation (DONE, pending owner review and commit). Next: M1-D, not started
- **Last updated:** 2026-11-28

Status values: `NOT STARTED` · `IN PROGRESS` · `DONE` · `BLOCKED`

> The milestone titles and stage breakdown below beyond M1-A are a provisional
> outline. Reconcile them with the project plan and update this file if they differ.

## Milestones

| # | Milestone | Scope (summary) | Status |
|---|-----------|-----------------|--------|
| M1 | Foundation | Repository, local infrastructure, core app skeleton, CI | IN PROGRESS |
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
| M1-D | Not yet defined (CI was originally pencilled in here) | NOT STARTED |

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

## M2–M8

Not started. Completed work, pending work, and verification results will be added
when each milestone begins.
