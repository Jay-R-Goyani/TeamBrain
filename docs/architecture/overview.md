# Architecture Overview

> **Implementation status (end of M1):** the ingestion write path below is implemented
> for two sources (synthetic Acme Retail data and the GitLab handbook): content + ACL are
> stored, raw content goes to SeaweedFS, and `DocumentChanged` events reach Kafka through an
> outbox. Keycloak holds the Acme users and groups. Not implemented: parsing/embedding workers,
> the query path, authentication and permission enforcement on reads (M2+). The document describes the target architecture. Each section is labelled **Planned** or
> **Implemented**; as milestones land, labels are updated and the
> [project progress tracker](../project-progress.md) records what was verified.

## Goals that drive the architecture

1. **Permission safety above everything.** A user must never receive information
   from a document they cannot access. This is a correctness requirement, not a
   feature.
2. **Grounded answers.** Answers are built only from retrieved, authorized content
   and cite their sources.
3. **Simple to run locally.** One `docker compose` environment, a single core
   application, a small number of workers.
4. **Evolvable.** Module boundaries inside the core are explicit so parts can be
   extracted later if there is a real reason (see
   [ADR 0001](../adr/0001-modular-monolith.md)).

## Components

| Component | Technology | Responsibility | Status |
|-----------|------------|----------------|--------|
| `apps/core` | Java 25, Spring Boot 4, Spring Modulith, Spring AI | System of record: connectors, permissions, search, answers, people, agents, audit, APIs | **M1:** schema, identity import, connector framework + Acme/handbook connectors, admin API (no auth). Spring AI not added yet |
| `apps/web` | React + TypeScript | End-user search, Q&A, people search | Planned |
| `apps/admin` | React + TypeScript | Connector setup, sync status, policy, audit views | Planned |
| `apps/slack-bot` | TBD | Slack front end; calls core APIs as the requesting user | Planned |
| `apps/mcp-server` | TBD | MCP front end; calls core APIs as the requesting user | Planned |
| `workers/` | Python | Parsing, embedding, reranking, sensitive-data detection, evaluation | Planned |
| PostgreSQL 17+ | pgvector + full-text search | Documents, chunks, ACLs, vectors, lexical index, audit | **Used (M1):** tenants, users, groups, connectors, documents + ACLs, outbox; pgvector enabled, `chunk` table empty |
| Redis | — | Caching, rate limiting, short-lived state | Local container running (M1-B); not yet used by any application |
| Kafka 4 | — | Asynchronous pipeline between core and workers | **Used (M1):** `connector.changes` topic receives `DocumentChanged` |
| Keycloak | OIDC | User authentication, identities, groups | **Running (M1):** realm `teambrain`, Acme users/groups; app login not wired yet (M2) |
| SeaweedFS | S3-compatible | Raw and parsed document objects | **Used (M1):** raw content, bucket `teambrain-documents` |
| Ollama | — | Local embedding / generation models for experimentation | Planned |

## Planned data flow

### Ingestion (write path)

```mermaid
flowchart LR
    S[Source system<br/>Drive / Confluence / Jira / Slack / GitHub]
    C[core: connectors]
    O[(SeaweedFS)]
    K{{Kafka}}
    W[Python workers<br/>parse · sensitive-data · embed]
    P[(PostgreSQL<br/>docs · chunks · ACLs<br/>vectors · FTS)]

    S -- content + permissions --> C
    C -- raw object --> O
    C -- document + ACL --> P
    C -- ingest event --> K
    K --> W
    W -- parsed object --> O
    W -- chunks + embeddings --> K
    K --> C
    C -- chunks inherit document ACL --> P
```

Key rules (planned):

- A connector must fetch **permissions together with content**. A document without
  resolved permissions is stored as not visible to anyone.
- Derived data (chunks, embeddings, summaries) **inherits** the source document's ACL.
  Workers never decide visibility.
- Permission changes at the source are synced independently of content changes, and
  sync freshness is tracked.

### Query (read path)

```mermaid
flowchart LR
    U[User via web / Slack / MCP]
    KC[Keycloak]
    Core[core: search / answers]
    P[(PostgreSQL)]
    R[workers: rerank]
    L[LLM via Spring AI]

    U -- authenticated request --> Core
    Core -- resolve identity & groups --> KC
    Core -- hybrid query<br/>filtered by user principals --> P
    P -- authorized chunks only --> Core
    Core --> R --> Core
    Core -- authorized context only --> L
    L -- answer --> Core
    Core -- answer + citations --> U
```

Key rules (planned):

- The user's principals (user id, groups, domains) are resolved **before** retrieval.
- The permission filter is applied **inside** the retrieval query, not as an optional
  afterthought, so unauthorized rows are never loaded into application memory for
  ranking or generation.
- A second authorization check runs on the final set of citations before the response
  is returned (defence in depth).
- Slack and MCP never use a privileged service identity to fetch content on a user's
  behalf; requests are always evaluated as the end user.
- Agents may only act with the requesting user's permissions and only for approved
  action types.

## Cross-cutting concerns (planned)

- **Audit:** queries, retrieved document ids, answers, and agent actions are recorded.
- **Sensitive data:** workers flag sensitive content (for example credentials or
  personal data) so policy can exclude or redact it.
- **Evaluation:** `evals/` will include permission-leak tests alongside retrieval and
  answer-quality tests; a leak is treated as a failing build.
- **Observability:** to be decided in a later milestone.

## Deployment (planned)

- **Local:** Docker Compose in `infra/`: PostgreSQL, Redis, Kafka, SeaweedFS and Keycloak
  (see the [local infrastructure runbook](../runbooks/local-infrastructure.md)). Ollama will be
  added when a milestone needs it.
- **Cloud:** AWS for demos only, provisioned with Terraform in `infra/terraform/`.

## Related documents

- [Database](database.md) and [connectors](connectors.md): what M1 actually built

- [Planned modules](modules.md)
- [ADR 0001 — Modular monolith](../adr/0001-modular-monolith.md)
- [Project progress](../project-progress.md)
