# TeamBrain

TeamBrain is an enterprise knowledge assistant. It connects to the tools a company
already uses, indexes their content **with the original access permissions attached**,
and lets employees search, ask grounded questions, find experts, and run approved
actions from one place: a web app, Slack, or any MCP-compatible client.

It is similar in concept to Glean, Microsoft 365 Copilot, and Atlassian Rovo.

> **Status: Milestone 6 complete (v0.6).** Sign in with Keycloak, search everything you're
> allowed to read across connected sources (hybrid keyword + semantic search over PostgreSQL and
> pgvector), ask questions answered by an LLM from those sources with validated citations, find
> people by evidence through a knowledge graph (projects, services, technologies, incidents,
> decisions), explore that graph, and run bounded agent investigations that may propose actions
> executed only after your explicit, hash-bound approval (simulated Jira/Slack in this
> environment). Permission-aware end to end, audited, measured by an evaluation suite. Live
> Google/Atlassian/Slack accounts and hosted models haven't been tested here; local models run
> through Ollama. See [docs/project-progress.md](docs/project-progress.md).

---

## Product goals

Employees should be able to:

- **Search** company knowledge across connected sources in one query.
- **Ask questions** and get answers grounded in company content, with citations to
  the source documents.
- **Find people and experts** based on what they own, write, and work on.
- **Use agents** to perform approved, audited actions (for example, creating a Jira
  ticket from a conversation).
- **Use TeamBrain where they work:** web app, Slack bot, and MCP server.

Planned source connectors: Google Drive, Confluence, Jira, Slack, GitHub.

## Security principles

The non-negotiable product rule:

> **A user must never receive information from a document they are not authorized
> to access.**

This rule shapes the whole design:

1. **Permissions travel with content.** Every ingested document and every derived
   artifact (chunks, embeddings, summaries, people signals) carries the access
   control information of its source.
2. **Deny by default.** If permissions for an item are unknown, stale beyond policy,
   or fail to resolve, the item is not returned.
3. **Filter before generation.** Retrieval only returns content the requesting user
   can access; the language model never sees unauthorized content, so it cannot leak
   it into an answer.
4. **Enforced everywhere.** The same rule applies to search, answers, people search,
   agents, Slack, and MCP. No channel gets a shortcut.
5. **No fake enforcement.** Until real permission enforcement exists, features that
   would need it are not built. Stubs that "allow all" are not permitted.
6. **No secrets in the repository.** Configuration comes from the environment;
   `.env` files are git-ignored.
7. **Auditable.** Queries, answers, and agent actions are designed to be traceable.

## Architecture overview

TeamBrain is a **modular monolith** for the core Java application, plus separately
deployed Python workers and, later, separate Slack and MCP applications.

```
            ┌──────────┐  ┌──────────┐  ┌───────────┐  ┌────────────┐
            │  Web app │  │  Admin   │  │ Slack bot │  │ MCP server │
            └────┬─────┘  └────┬─────┘  └─────┬─────┘  └─────┬──────┘
                 └─────────────┴──────┬───────┴──────────────┘
                                      ▼
                     ┌──────────────────────────────────┐
                     │  core  (Spring Boot + Modulith)  │◄──── Keycloak (identity)
                     │  connectors · permissions ·      │
                     │  search · answers · people ·     │
                     │  agents · audit                  │
                     └───┬─────────┬──────────┬─────────┘
                         │         │          │
                  PostgreSQL     Redis      Kafka ◄────► Python workers
                  + pgvector                            (parse, embed, rerank,
                  + full-text                            sensitive-data, eval)
                         │
                     SeaweedFS (raw / parsed objects)
```

Implemented (M1–M6): the core app (identity, documents, connectors, permissions, indexing,
search, knowledge graph, answers, agents, audit, admin) with six connectors, the web app, PostgreSQL
+ pgvector, Redis (permission cache, rate limits), Kafka, SeaweedFS and Keycloak. Text extraction
and embeddings run inside the core app (ADR 0005); the Python workers, Slack bot and MCP server are
planned. Details:

- [docs/architecture/overview.md](docs/architecture/overview.md) — components and data flow
- [docs/architecture/modules.md](docs/architecture/modules.md) — core modules and boundaries
- [docs/architecture/database.md](docs/architecture/database.md) — schema, tenant model, ACLs, versions
- [docs/architecture/connectors.md](docs/architecture/connectors.md) — connector SPI, sync, events, locking
- [docs/adr/0001-modular-monolith.md](docs/adr/0001-modular-monolith.md) — why a modular monolith
- [docs/adr/0002-connector-sync-model.md](docs/adr/0002-connector-sync-model.md) — how syncing, versions and ACLs work
- [docs/architecture/identity-and-permissions.md](docs/architecture/identity-and-permissions.md) — source identities, ACL principals, fail-closed rules
- [docs/connectors/](docs/connectors/README.md) — setup guides for Google Drive, Confluence, Jira, Slack
- [docs/architecture/permissions.md](docs/architecture/permissions.md) — how access is decided (principals, early filter, late check, cache)
- [docs/development/permissions-guide.md](docs/development/permissions-guide.md) and [docs/testing/security-testing.md](docs/testing/security-testing.md) — using and testing it
- [docs/development/local-development.md](docs/development/local-development.md) — run the whole MVP locally; [docs/demo.md](docs/demo.md) — demo script
- [docs/architecture/search-and-answers.md](docs/architecture/search-and-answers.md) — indexing, search, answers, citations; [frontend.md](docs/architecture/frontend.md); [evaluation.md](docs/architecture/evaluation.md)
- [docs/architecture/knowledge-graph.md](docs/architecture/knowledge-graph.md) — entities, relationships, evidence, permissions, Expert Finder, exploration
- [docs/architecture/agents.md](docs/architecture/agents.md) — agents, tools, limits, approved actions, audit, prompt-injection defences; [ADR 0007](docs/adr/0007-agents-and-approved-actions.md)
- [docs/api/README.md](docs/api/README.md) — employee API (OpenAPI contract)

## Technology stack

| Area                  | Technology                                             |
|-----------------------|--------------------------------------------------------|
| Core language/runtime | Java 25                                                |
| Core framework        | Spring Boot 4, Spring Modulith                         |
| Models                | Ollama locally or any OpenAI-compatible API (small HTTP clients, ADR 0005) |
| Web                   | React 19, TypeScript, Vite, TanStack Query, Tailwind   |
| Database              | PostgreSQL 17+ with pgvector and built-in full-text search |
| Cache                 | Redis                                                  |
| Messaging             | Kafka 4                                                |
| Identity              | Keycloak                                               |
| Object storage        | SeaweedFS (S3-compatible, local)                       |
| Local models          | Ollama                                                 |
| Workers               | Python (parsing, embedding, reranking, sensitive-data detection, evaluation) |
| Frontend              | React + TypeScript                                     |
| Local environment     | Docker Compose                                         |
| Cloud (later)         | AWS, for demos/deployment only, via Terraform          |

## Repository structure

Items marked *(planned)* do not exist yet.

```
teambrain/
├── apps/
│   ├── core/                Spring Boot modular monolith (see apps/core/README.md); Dockerfile
│   ├── web/                 Web app (React; see docs/architecture/frontend.md); Dockerfile (nginx)
│   ├── admin/, slack-bot/, mcp-server/   (planned)
├── kayzen/                    Kayzen Technology synthetic data generator (Python, see kayzen/README.md)
├── workers/                 (planned) Python workers
├── infra/
│   ├── docker-compose.yml   Local dev: Postgres, Redis, Kafka, SeaweedFS, Keycloak
│   ├── deploy/              Staging / single-host deployment: app images, Caddy TLS, backup/restore/smoke scripts
│   ├── keycloak/            Realm file (see infra/keycloak/README.md)
│   ├── redis/               Redis configuration
│   ├── scripts/             infra-check and infra-reset
│   └── terraform/           (planned)
├── evals/                   Evaluation datasets, reports (results/, git-ignored) and the load test (load/)
├── docs/
│   ├── adr/                 Architecture decision records
│   ├── architecture/        Overview, modules, database, connectors
│   ├── runbooks/            Local infrastructure; seeding and ingestion
│   ├── operations/          Deployment, monitoring, backup and recovery, runbook
│   ├── security/            Security model
│   ├── product/             User guide (employees, workspace admins)
│   ├── ci.md                What CI runs
│   ├── learning-log/        Weekly notes
│   ├── development-conventions.md
│   └── project-progress.md  Milestone tracker
├── .github/workflows/ci.yml GitHub Actions
├── .env.example             Local configuration template (copy to .env)
├── .data/                   (git-ignored) local clones, e.g. the GitLab handbook
├── Makefile                 Developer entry point
└── README.md
```

## Local development prerequisites

Tools marked "now" are needed to run what exists today. The rest will be needed
as milestones land.

| Tool                     | Needed from | Purpose                                   |
|--------------------------|-------------|-------------------------------------------|
| Git                      | now         | Version control                           |
| GNU Make                 | now         | `make` entry points                       |
| Docker + Docker Compose v2 | now       | Local infrastructure (give Docker ≥ 4 GB memory) |
| bash 3.2+ and curl 7.75+ | now         | Infrastructure scripts (preinstalled on macOS) |
| JDK 25                   | now         | Build and run `apps/core` (Gradle itself comes via the wrapper) |
| Python 3.10+             | now         | Kayzen generator (`make` picks a suitable interpreter; CI uses 3.12) |
| Node.js (LTS) + a package manager | frontend | `apps/web`, `apps/admin`          |
| Ollama (optional)        | AI features | Local model experimentation (may also run in Docker) |

Exact versions will be pinned in build files when each component is created.

## Getting started

From a fresh clone (Docker running, JDK 25, Python 3.10+):

```sh
cp .env.example .env      # local config; .env is git-ignored, values are dev placeholders
make infra-up             # Postgres, Redis, Kafka, SeaweedFS, Keycloak; waits until healthy (~1 min first time)
make infra-check          # PASS/FAIL check of every service
make seed                 # generate Kayzen Technology, run DB migrations, load users/groups into Postgres + Keycloak, verify
make handbook-clone       # optional: local copy of the public GitLab handbook (~150 MB)
make ingest               # register the Kayzen sample-data connector and sync it once
make test                 # all Java, Python and web unit tests (Java tests start their own containers)
make app-run              # optional: run the API on 127.0.0.1:8080; scheduler re-syncs connectors
TOKEN=$(make -s admin-token)   # Keycloak token for the admin API (see docs/connectors/README.md)
```

Connecting Google Drive, Confluence, Jira or Slack needs your own account/app credentials:
[docs/connectors](docs/connectors/README.md).

| Service | Host address | Notes |
|---------|--------------|-------|
| PostgreSQL 17 + pgvector | `localhost:15432` | `docker compose exec postgres psql -U teambrain -d teambrain` |
| Kafka 4 (KRaft) | `localhost:19092` | topic `connector.changes` |
| SeaweedFS (S3 API) | `http://localhost:18333` | bucket `teambrain-documents` |
| Keycloak 26.8 | `http://localhost:18080` | realm `teambrain`; admin from `.env` |
| Redis 8 | `localhost:16379` | permission cache, rate limits |

All ports are bound to `127.0.0.1`; everything is development-only configuration. How to inspect
each piece (Postgres rows, Kafka events, S3 objects, Keycloak users):
[seeding and ingestion runbook](docs/runbooks/seed-and-ingest.md). Infrastructure details and
troubleshooting: [local infrastructure runbook](docs/runbooks/local-infrastructure.md).

## Commands

Run `make help` to list targets. Current state:

| Command | What it does |
|---------|--------------|
| `make infra-up` / `up` | Start the stack and wait until healthy |
| `make infra-down` / `down` | Stop the stack (data kept) |
| `make infra-ps`, `infra-logs [SERVICE=x]`, `infra-config` | Inspect |
| `make infra-check` | PASS/FAIL checks of every service, incl. Keycloak |
| `make infra-reset` | **Destructive:** delete all local infrastructure data (asks first) |
| `make kayzen-generate` | Generate the Kayzen dataset (deterministic) |
| `make seed` | Generate + load users/groups into Postgres and Keycloak + verify (idempotent) |
| `make kayzen-verify` | Check Postgres and Keycloak match the generated users/groups |
| `make handbook-clone`, `handbook-update` | Local GitLab handbook clone |
| `make ingest` | Register and sync the Kayzen sample data once (`INCLUDE_HANDBOOK=true` adds the GitLab handbook) |
| `make app-build`, `app-test`, `app-modules` | Build / test the core app |
| `make app-run`, `app-check` | Run the core app / smoke-test it |
| `make observability-up` / `-down`, `make app-run-observed` | Prometheus, Tempo and Grafana (http://localhost:13000); the app with metrics and traces sent to them |
| `make kayzen-test` | Generator lint + tests |
| `make admin-token` | Print a Keycloak token for the admin API |
| `make connectors-test` | Connector tests (fake Google/Atlassian/Slack APIs) |
| `make connectors-check` | PASS/FAIL per connector of the running app |
| `make test-live-connectors` | Opt-in tests against real accounts (`TB_LIVE_*` variables) |
| `make permissions-test` | All permission tests (targeted, cache, source checks, Kayzen truth oracle, leak suite) |
| `make permissions-leak-test` | Randomized leak suite only (≥ 10,000 checks vs an independent oracle) |
| `make permissions-performance-test` | `principalsOf` / visibility latency report |
| `make web-install`, `make web-dev` | Web app on http://localhost:5173 |
| `make web-build`, `make web-test`, `make e2e` | Web build, unit tests, browser end-to-end tests |
| `make indexing-test`, `make search-test`, `make answer-test` | M4 areas |
| `make evaluation`, `make evaluation-live` | Search/answer evaluation report (deterministic / local models) |
| `make search-performance-test` | Search latency report |
| `make test` | All tests (Java, Python, web unit tests) |
| `make eval` | Same as `make evaluation` |

Unimplemented targets exit with a non-zero status and an explanatory message; they
never pretend to succeed.

## How milestones are completed

Work is split into 8 milestones, each broken into small stages (M1-A, M1-B, ...).
A stage is complete only when:

1. Its scope is implemented — and nothing beyond its scope.
2. Its verification checks have actually been run and their results recorded in
   [docs/project-progress.md](docs/project-progress.md).
3. Documentation reflects what is *implemented*, separately from what is *planned*.
4. Changes have been reviewed (including all AI-generated code).

See [docs/development-conventions.md](docs/development-conventions.md) for branch,
commit, testing, and AI-assistant conventions.

## Current status

- **M1-A — Repository foundation:** done.
- **M1-B — Local Docker infrastructure:** done.
- **M1-C — Core application foundation and module boundaries:** done.
- **M1-D…J — Schema, Kayzen data, Keycloak, connector framework, Kayzen + handbook connectors, CI:** done.
- **Milestone 1:** complete with documented warnings.
- **Milestone 2 — real connectors:** complete with warnings (see the tracker).
- **Milestone 3 — permissions you can prove (v0.3):** complete with warnings (see the tracker).
- **Milestone 4 — search, AI answers, evaluation, MVP (v0.4):** complete with warnings (see the tracker).
- **Milestone 5 — grounded answers and MVP demo (v0.5):** complete (chat redesign, admin area, answer quality passes).
- **Milestone 6 — knowledge graph, expert discovery, agents and approved actions (v0.6):** complete with documented limits (simulated action execution, rule-based planner).
- **Release readiness (M1–M6 hardening, 2026-11-30):** security, reliability, AI-quality and
  performance fixes; container images, a staging/single-host deployment with TLS, backups and
  restore, monitoring and operations docs. Report: [docs/reports/release-readiness.md](docs/reports/release-readiness.md).
- **Real-company readiness (2026-12-05):** directory import and just-in-time accounts, counting and summary
  questions, OCR, multilingual retrieval, Drive group members, faster Confluence/Jira permission checks, several
  connectors per type, an opt-in model planner and opt-in live Jira actions. Guide:
  [docs/operations/connecting-your-company.md](docs/operations/connecting-your-company.md); [ADR 0008](docs/adr/0008-real-company-readiness.md).
- **Observability (2026-12-05):** every request traced down to each model call (OpenTelemetry), shown to
  workspace admins in **Admin → Requests** (waterfall, tokens, time to first token, failures; never content),
  plus a local Prometheus + Tempo + Grafana stack with a dashboard and alert rules. Guide:
  [docs/operations/monitoring.md](docs/operations/monitoring.md); [ADR 0009](docs/adr/0009-request-tracing.md).
- M7–M8 (Slack bot, MCP server): not started.

Full tracker: [docs/project-progress.md](docs/project-progress.md).
