# Architecture Overview

> **Implementation status (v0.6):** ingestion from six sources (demo company, GitLab handbook,
> Google Drive, Confluence, Jira, Slack) with source permissions, identities, deletions, webhooks and
> reconciliation; permission enforcement on every read; indexing (Tika extraction, chunking,
> embeddings) inside the core app ([ADR 0005](../adr/0005-indexing-search-answers.md));
> permission-aware hybrid search; grounded answers with validated citations; the knowledge graph and
> Expert Finder; bounded agents with hash-approved actions; the web app with a workspace admin area;
> request tracing; the [MCP server](mcp-server.md); and the
> [sensitive-data worker](../../workers/sensitive-data/README.md), a Python consumer of `connector.changes`.
> Not implemented yet: the Slack bot. Diagrams below show the target architecture;
> [results](../results.md) records what was measured and verified.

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
| `apps/core` | Java 25, Spring Boot 4, Spring Modulith | System of record: connectors, permissions, indexing, search, answers, people, agents, audit, APIs | **M1–M4:** everything except `people` and `agents`; model calls through small HTTP clients (no Spring AI, ADR 0005) |
| `apps/web` | React + TypeScript | End-user search, Q&A, people search | **M4:** sign-in, search, answers with citations, preview, feedback (people search planned) |
| `apps/admin` | React + TypeScript | Connector setup, sync status, policy, audit views | Planned |
| `apps/slack-bot` | TBD | Slack front end; calls core APIs as the requesting user | Planned |
| `apps/mcp-server` | Python, MCP SDK | MCP front end; calls core APIs as the requesting user | **Implemented:** stdio, device sign-in, read-only tools ([mcp-server.md](mcp-server.md)) |
| `workers/` | Python | Parsing, embedding, reranking, sensitive-data detection, evaluation | **sensitive-data implemented** (consumes `connector.changes`, [README](../../workers/sensitive-data/README.md)); parsing and embedding run in `apps/core` (ADR 0005) |
| PostgreSQL 17+ | pgvector + full-text search | Documents, chunks, ACLs, vectors, lexical index, audit | **Used:** tenants, users, groups, connectors, documents + ACLs, outbox, chunks with vectors (HNSW) and full-text index, conversations, audit |
| Redis | — | Caching, rate limiting, short-lived state | **Used (M3–M4):** permission cache, per-user rate limits (both fail safe without Redis) |
| Kafka 4 | — | Asynchronous pipeline between core and workers | **Used (M1):** `connector.changes` topic receives `DocumentChanged`; consumed by the sensitive-data worker (group `sensitive-data`) |
| Keycloak | OIDC | User authentication, identities, groups | **Used:** realm `teambrain`; web sign-in (PKCE), the `tenant` claim, admin API tokens |
| SeaweedFS | S3-compatible | Raw and parsed document objects | **Used (M1):** raw content, bucket `teambrain-documents` |
| Ollama | — | Local embedding / generation models | **Used (M4):** `nomic-embed-text`, a chat model (default `qwen3-coder:30b`); any OpenAI-compatible API works too |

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
    C -- chunks join the live document ACL --> P
```

Key rules (planned):

- A connector must fetch **permissions together with content**. A document without
  resolved permissions is stored as not visible to anyone.
- Derived data (chunks, embeddings, summaries) is only ever read through its document's
  current ACL (chunks have no copy of it). Workers never decide visibility.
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
    L[LLM: Ollama or OpenAI-compatible]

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
- **Sensitive data:** the sensitive-data worker flags credentials and personal data per document
  for workspace admins (implemented, [security](../security/sensitive-data.md)); using findings to
  exclude or redact content is still planned.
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
- [MCP server](mcp-server.md): a thin adapter over the employee API, as the signed-in user
- [ADR 0001 — Modular monolith](../adr/0001-modular-monolith.md)
- [Measured results](../results.md)
