# ADR 0011: Why each infrastructure component is there

- **Status:** Accepted
- **Date:** 2026-12-06
- **Milestone:** M7

## Context

The local stack runs PostgreSQL (with pgvector), Redis, Kafka, SeaweedFS and Keycloak next to one
Spring Boot application. For a system with no production users that is a lot, and every component is
something to run, upgrade, back up and secure. This ADR records what each one does that the others
can't, what the cheaper alternative would be, and what to cut first if the footprint has to shrink.
Earlier decisions it builds on: [0001](0001-modular-monolith.md) (modular monolith),
[0002](0002-connector-sync-model.md) (outbox to Kafka), [0004](0004-permission-enforcement.md)
(permission enforcement), [0005](0005-indexing-search-answers.md) (search in PostgreSQL),
[0010](0010-sensitive-data-worker.md) (the first Kafka consumer).

## Decisions

| Component | What it does here | Why not something smaller | If it had to go |
|-----------|-------------------|---------------------------|-----------------|
| **PostgreSQL + pgvector** | Documents, ACLs, chunks, vectors, full-text index, knowledge graph, outbox, audit | The permission filter runs **in the same SQL statement** as keyword and vector retrieval, so there is no second store whose copy of the ACLs can drift. A separate vector database would need ACLs copied into it and kept in sync on every revocation — the exact failure this project exists to prevent. | Never; it is the system of record. |
| **Keycloak** | OIDC sign-in (PKCE for the web app), the `groups` and `tenant` claims, the device flow for the MCP server, a service account for the worker, roles | Writing token issuance, MFA, brute-force protection and session handling is not this project's problem, and hosted IdPs don't run locally or in CI. | Swap for any OIDC provider: core only validates JWTs (issuer, `azp`, roles). |
| **Kafka** | Carries `DocumentChanged` from the transactional outbox to out-of-process consumers (the [sensitive-data worker](../../workers/sensitive-data/README.md), [ADR 0010](0010-sensitive-data-worker.md)); keyed per document, so one document's changes arrive in order | A polling job table in PostgreSQL would work at this scale. Kafka was chosen because consumers in other languages, consumer groups, per-key ordering and replay from an offset come with it, and the outbox already guarantees nothing is lost between commit and send. | Replace with a `document_change` table polled by consumers; the outbox and event types stay. |
| **Redis** | Effective-principal cache (with generation counters so a revocation can't be overwritten by a stale write-back), per-user rate limits | Measured: principals cached p95 0.48–0.69 ms vs 2.5–5.0 ms uncached. On **one** instance an in-process cache would be enough; Redis is what makes invalidation and rate limits correct across several instances. Every decision falls back to PostgreSQL when Redis is down. | First to cut for a single-instance deployment: an in-process cache with the same generation scheme. |
| **SeaweedFS** (S3 API) | Raw and extracted document bodies, kept out of PostgreSQL rows | Large bodies in the database bloat backups and vacuum. Speaking S3 means a deployment points at real S3 (or MinIO) without code changes. | Second to cut: a local-directory implementation of `ObjectStore` (today a concrete S3 client class, so this needs an interface extracted first). |

Spring Modulith is a library, not infrastructure: it enforces module boundaries in tests and provides
the event publication registry that is the outbox feeding Kafka.

## Consequences

- The local stack needs Docker with ≥ 4 GB of memory; `make infra-up` waits for every service's
  health check, and `make infra-check` reports each one.
- Nothing above is required for correctness of permissions except PostgreSQL: Redis falls back to the
  database, and Kafka consumers are optional (the core app indexes in-process, ADR 0005).
- What has not been measured is multi-instance behaviour, which is the main reason Redis exists. Until
  it is, the honest description of Redis is "ready for more than one instance", not "needed".
