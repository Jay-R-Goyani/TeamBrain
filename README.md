# TeamBrain

TeamBrain is an enterprise knowledge assistant. It connects to the tools a company
already uses, indexes their content **with the original access permissions attached**,
and lets employees search, ask grounded questions, find experts, and run approved
actions from one place: a web app, Slack, or any MCP-compatible client.

It is similar in concept to Glean, Microsoft 365 Copilot, and Atlassian Rovo.

> **Status: Milestone 3 complete with warnings — v0.3, permission-aware knowledge foundation.** Every document's
> visibility is decided from synced identities, nested groups and ACLs, in PostgreSQL, with a
> late check that re-verifies stale permissions at the source and fails closed. Proven against
> two independent oracles (randomized leak suite, the Acme generator's ground truth). Live
> Google/Atlassian/Slack accounts haven't been connected here; search/answers start in M4.
> See [docs/project-progress.md](docs/project-progress.md).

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

Implemented so far: core (identity, documents, connectors, admin modules) with six connectors,
PostgreSQL, Kafka, SeaweedFS, and Keycloak (Acme users/groups; admin API tokens). Redis runs but
is unused.
Everything else in the diagram is planned. Details:

- [docs/architecture/overview.md](docs/architecture/overview.md) — components and data flow
- [docs/architecture/modules.md](docs/architecture/modules.md) — planned core modules and boundaries
- [docs/architecture/database.md](docs/architecture/database.md) — schema, tenant model, ACLs, versions
- [docs/architecture/connectors.md](docs/architecture/connectors.md) — connector SPI, sync, events, locking
- [docs/adr/0001-modular-monolith.md](docs/adr/0001-modular-monolith.md) — why a modular monolith
- [docs/adr/0002-connector-sync-model.md](docs/adr/0002-connector-sync-model.md) — how syncing, versions and ACLs work
- [docs/architecture/identity-and-permissions.md](docs/architecture/identity-and-permissions.md) — source identities, ACL principals, fail-closed rules
- [docs/connectors/](docs/connectors/README.md) — setup guides for Google Drive, Confluence, Jira, Slack
- [docs/architecture/permissions.md](docs/architecture/permissions.md) — how access is decided (principals, early filter, late check, cache)
- [docs/development/permissions-guide.md](docs/development/permissions-guide.md) and [docs/testing/security-testing.md](docs/testing/security-testing.md) — using and testing it

## Technology stack

| Area                  | Technology                                             |
|-----------------------|--------------------------------------------------------|
| Core language/runtime | Java 25                                                |
| Core framework        | Spring Boot 4, Spring Modulith, Spring AI              |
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
│   ├── core/                Spring Boot modular monolith (see apps/core/README.md)
│   ├── web/, admin/, slack-bot/, mcp-server/   (planned)
├── acme/                    Acme Retail synthetic data generator (Python, see acme/README.md)
├── workers/                 (planned) Python workers
├── infra/
│   ├── docker-compose.yml   Postgres, Redis, Kafka, SeaweedFS, Keycloak
│   ├── keycloak/            Realm file (see infra/keycloak/README.md)
│   ├── redis/               Redis configuration
│   ├── scripts/             infra-check and infra-reset
│   └── terraform/           (planned)
├── evals/                   (planned) evaluations
├── docs/
│   ├── adr/                 Architecture decision records
│   ├── architecture/        Overview, modules, database, connectors
│   ├── runbooks/            Local infrastructure; seeding and ingestion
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
| Python 3.10+             | now         | Acme generator (`make` picks a suitable interpreter; CI uses 3.12) |
| Node.js (LTS) + a package manager | frontend | `apps/web`, `apps/admin`          |
| Ollama (optional)        | AI features | Local model experimentation (may also run in Docker) |

Exact versions will be pinned in build files when each component is created.

## Getting started

From a fresh clone (Docker running, JDK 25, Python 3.10+):

```sh
cp .env.example .env      # local config; .env is git-ignored, values are dev placeholders
make infra-up             # Postgres, Redis, Kafka, SeaweedFS, Keycloak; waits until healthy (~1 min first time)
make infra-check          # PASS/FAIL check of every service
make seed                 # generate Acme Retail, run DB migrations, load users/groups into Postgres + Keycloak, verify
make handbook-clone       # optional: local copy of the public GitLab handbook (~150 MB)
make ingest               # register the Acme (+ handbook) connectors and sync them once
make test                 # all Java + Python tests (Java tests start their own containers)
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
| Redis 8 | `localhost:16379` | not used by the app yet |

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
| `make acme-generate` | Generate the Acme dataset (deterministic) |
| `make seed` | Generate + load users/groups into Postgres and Keycloak + verify (idempotent) |
| `make acme-verify` | Check Postgres and Keycloak match the generated users/groups |
| `make handbook-clone`, `handbook-update` | Local GitLab handbook clone |
| `make ingest` | Register and sync the Acme and handbook connectors once |
| `make app-build`, `app-test`, `app-modules` | Build / test the core app |
| `make app-run`, `app-check` | Run the core app / smoke-test it |
| `make acme-test` | Generator lint + tests |
| `make admin-token` | Print a Keycloak token for the admin API |
| `make connectors-test` | Connector tests (fake Google/Atlassian/Slack APIs) |
| `make connectors-check` | PASS/FAIL per connector of the running app |
| `make test-live-connectors` | Opt-in tests against real accounts (`TB_LIVE_*` variables) |
| `make permissions-test` | All permission tests (targeted, cache, source checks, Acme truth oracle, leak suite) |
| `make permissions-leak-test` | Randomized leak suite only (≥ 10,000 checks vs an independent oracle) |
| `make permissions-performance-test` | `principalsOf` / visibility latency report |
| `make test` | All tests (Java + Python) |
| `make eval` | Not implemented (fails with a message) |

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
- **M1-D…J — Schema, Acme data, Keycloak, connector framework, Acme + handbook connectors, CI:** done.
- **Milestone 1:** complete with documented warnings.
- **Milestone 2 — real connectors:** complete with warnings (see the tracker).
- **Milestone 3 — permissions you can prove (v0.3):** complete with warnings (see the tracker).
- M4–M8: not started.

Full tracker: [docs/project-progress.md](docs/project-progress.md).
