# TeamBrain

TeamBrain is an enterprise knowledge assistant. It connects to the tools a company
already uses, indexes their content **with the original access permissions attached**,
and lets employees search, ask grounded questions, find experts, and run approved
actions from one place: a web app, Slack, or any MCP-compatible client.

It is similar in concept to Glean, Microsoft 365 Copilot, and Atlassian Rovo.

> **Status:** Milestone 1-C (core application foundation) is complete. The local
> infrastructure stack runs, and `apps/core` starts with enforced module boundaries,
> a verification endpoint, and health checks. **No product functionality is
> implemented yet.** Everything below that describes product behaviour is the
> *target design*. See [docs/project-progress.md](docs/project-progress.md) for exact
> status.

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

All components in this diagram are **planned**. Details:

- [docs/architecture/overview.md](docs/architecture/overview.md) — components and data flow
- [docs/architecture/modules.md](docs/architecture/modules.md) — planned core modules and boundaries
- [docs/adr/0001-modular-monolith.md](docs/adr/0001-modular-monolith.md) — why a modular monolith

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
├── apps/                    Deployable applications (see apps/README.md)
│   ├── web/                 (planned) React + TypeScript end-user app
│   ├── admin/               (planned) Admin console
│   ├── core/                Spring Boot modular monolith (foundation, see apps/core/README.md)
│   ├── slack-bot/           (planned) Slack integration
│   └── mcp-server/          (planned) MCP server
├── workers/                 Python workers (see workers/README.md)
├── acme/                    Synthetic demo company data (see acme/README.md)
├── infra/                   Local and cloud infrastructure (see infra/README.md)
│   ├── docker-compose.yml   Local stack: PostgreSQL, Redis, Kafka, SeaweedFS
│   ├── redis/               Redis configuration
│   ├── scripts/             Infrastructure check and reset scripts
│   └── terraform/           (planned)
├── evals/                   Retrieval/answer/security evaluations (see evals/README.md)
├── docs/
│   ├── adr/                 Architecture decision records
│   ├── architecture/        Architecture overview and module design
│   ├── learning-log/        Weekly learning notes
│   ├── runbooks/            Operational runbooks
│   ├── development-conventions.md
│   └── project-progress.md  Milestone tracker
├── .github/workflows/       (planned) CI pipelines
├── .env.example             Local configuration template (copy to .env)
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
| Python 3.12+             | workers     | Python workers and evaluations            |
| Node.js (LTS) + a package manager | frontend | `apps/web`, `apps/admin`          |
| Ollama (optional)        | AI features | Local model experimentation (may also run in Docker) |

Exact versions will be pinned in build files when each component is created.

## Getting started: local infrastructure

```sh
cp .env.example .env      # local config; .env is git-ignored, values are dev placeholders
make infra-up             # start PostgreSQL, Redis, Kafka, SeaweedFS and wait until healthy
make infra-check          # PASS/FAIL verification of every service
make infra-down           # stop (data is kept)
```

| Service | Image | Host address |
|---------|-------|--------------|
| PostgreSQL 17 + pgvector | `pgvector/pgvector:0.8.7-pg17-bookworm` | `localhost:15432` |
| Redis | `redis:8.8.4-alpine` | `localhost:16379` |
| Kafka 4 (KRaft) | `apache/kafka:4.3.2` | `localhost:19092` |
| SeaweedFS (S3 API) | `chrislusf/seaweedfs:4.54` | `http://localhost:18333` |

Development only. Ports are bound to `127.0.0.1`. For connection details, logs,
persistence, reset, troubleshooting, and Apple Silicon notes, see the
[local infrastructure runbook](docs/runbooks/local-infrastructure.md).

## Getting started: core application

```sh
make app-build            # compile, run all tests (incl. module verification), package
make app-run              # start on http://127.0.0.1:8080 (Ctrl+C to stop)
make app-check            # in another terminal: PASS/FAIL smoke check of the running app
```

| Endpoint | Purpose |
|----------|---------|
| `GET /api/v1/ping` | Foundation/verification endpoint |
| `GET /actuator/health` (`/liveness`, `/readiness`) | Health: status only, no details |

The app does not use the infrastructure stack yet, and has no authentication, so it
binds to `127.0.0.1` only. For configuration, error format, module structure, and
tests, see [apps/core/README.md](apps/core/README.md).

## Commands

Run `make help` to list targets. Current state:

| Command      | Purpose (target behaviour)                          | Status            |
|--------------|-----------------------------------------------------|-------------------|
| `make help`  | List available targets                              | Works             |
| `make infra-up` (`make up`) | Start infrastructure, wait until all services are healthy | Works (M1-B) |
| `make infra-down` (`make down`) | Stop infrastructure; data volumes are kept   | Works (M1-B) |
| `make infra-ps` | Container state, health and ports                | Works (M1-B) |
| `make infra-logs` | Follow logs (`SERVICE=<name>` for one service) | Works (M1-B) |
| `make infra-check` | Verify every service; PASS/FAIL, non-zero exit on failure | Works (M1-B) |
| `make infra-config` | Validate `.env` and the compose file          | Works (M1-B) |
| `make infra-reset` | **Destructive:** delete all local infrastructure data (typed confirmation) | Works (M1-B) |
| `make app-build` | Compile, test, package `apps/core`               | Works (M1-C) |
| `make app-test` (`make test`) | Run all tests, incl. Spring Modulith verification | Works (M1-C) |
| `make app-modules` | Run only module-boundary tests; writes diagrams | Works (M1-C) |
| `make app-run` | Run `apps/core` on `127.0.0.1:8080`                | Works (M1-C) |
| `make app-check` | Smoke-check the running app; PASS/FAIL          | Works (M1-C) |
| `make seed`  | Load the synthetic Acme dataset                     | Not implemented   |
| `make eval`  | Run retrieval, answer-quality and permission evals  | Not implemented   |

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
- Everything else: not started.

Full tracker: [docs/project-progress.md](docs/project-progress.md).
