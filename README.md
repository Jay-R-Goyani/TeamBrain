# TeamBrain

TeamBrain is an enterprise knowledge assistant. It connects to the tools a company
already uses, indexes their content **with the original access permissions attached**,
and lets employees search, ask grounded questions, find experts, and run approved
actions from one place: a web app, Slack, or any MCP-compatible client.

It is similar in concept to Glean, Microsoft 365 Copilot, and Atlassian Rovo.

> **Status:** Milestone 1-A (repository foundation) is in progress. **No application
> code is implemented yet.** Everything below that describes runtime behaviour is the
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
│   ├── core/                (planned) Spring Boot modular monolith
│   ├── slack-bot/           (planned) Slack integration
│   └── mcp-server/          (planned) MCP server
├── workers/                 Python workers (see workers/README.md)
├── acme/                    Synthetic demo company data (see acme/README.md)
├── infra/                   Local and cloud infrastructure (see infra/README.md)
│   ├── docker-compose.yml   (planned, M1-B)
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
├── Makefile                 Developer entry point
└── README.md
```

## Local development prerequisites

These will be needed as milestones land. Nothing needs to be installed to read the
repository today.

| Tool                     | Needed from | Purpose                                   |
|--------------------------|-------------|-------------------------------------------|
| Git                      | now         | Version control                           |
| GNU Make                 | now         | `make` entry points                       |
| Docker + Docker Compose v2 | M1-B      | Local infrastructure                      |
| JDK 25                   | core app    | Build and run `apps/core`                 |
| Python 3.12+             | workers     | Python workers and evaluations            |
| Node.js (LTS) + a package manager | frontend | `apps/web`, `apps/admin`          |
| Ollama (optional)        | AI features | Local model experimentation (may also run in Docker) |

Exact versions will be pinned in build files when each component is created.

## Commands

Run `make help` to list targets. Current state:

| Command      | Purpose (target behaviour)                          | Status            |
|--------------|-----------------------------------------------------|-------------------|
| `make help`  | List available targets                              | Works             |
| `make up`    | Start local infrastructure with Docker Compose      | Not implemented (M1-B) |
| `make down`  | Stop local infrastructure                           | Not implemented (M1-B) |
| `make seed`  | Load the synthetic Acme dataset                     | Not implemented   |
| `make test`  | Run all test suites                                 | Not implemented   |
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

- **M1-A — Repository foundation:** in progress.
- Everything else: not started.

Full tracker: [docs/project-progress.md](docs/project-progress.md).
