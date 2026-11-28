# ADR 0001: Modular monolith for the core application

- **Status:** Accepted
- **Date:** 2026-11-28
- **Milestone:** M1-A

## Context

TeamBrain needs connectors, permission sync, indexing, hybrid search, grounded
answer generation, people search, agents, and audit. These areas are tightly
related: almost every read path depends on the permission model and the document
model.

The project is built by a small team, runs locally on a laptop with Docker Compose,
and is only deployed to AWS for demos. The most important requirement is that
permissions are enforced consistently on every path.

Some work (document parsing, embedding, reranking, sensitive-data detection,
evaluation) is best served by the Python ecosystem.

## Decision

1. Build the core as a **single Spring Boot application** (`apps/core`) organised
   into explicit modules with **Spring Modulith**. Module boundaries are verified by
   tests, and modules communicate through public APIs and application events.
2. Run **Python workers** as separate processes in `workers/`, communicating with the
   core through **Kafka**. Workers do not own or decide permissions.
3. Build **Slack** and **MCP** integrations as separate thin applications in later
   milestones; they call core APIs as the end user.
4. Use **PostgreSQL** (with pgvector and built-in full-text search) as the single
   primary datastore, so documents, ACLs, and index entries can be filtered together
   in one query.

## Alternatives considered

- **Microservices from the start.** Rejected for now: operational overhead is high
  for a small team, and splitting permissions, documents, and search across services
  makes it harder to guarantee that every query is permission-filtered consistently.
- **Unstructured monolith.** Rejected: boundaries erode quickly, making permission
  logic easy to duplicate or bypass. Spring Modulith gives enforceable boundaries at
  low cost.
- **All-Python or all-Java.** Rejected: Java/Spring suits the transactional,
  security-sensitive core; Python has the strongest parsing and ML tooling.
- **Separate vector database.** Deferred: pgvector keeps vectors, text, and ACLs in
  one place. Revisit only if measured scale requires it.

## Consequences

- Positive: one deployable for core logic; permission checks live in one module and
  are easy to audit; simple local development; modules can be extracted later along
  tested boundaries.
- Negative: core scales as a unit; module discipline must be enforced by tests and
  review; Kafka adds an operational component even locally.
- Follow-up: module boundaries in [modules.md](../architecture/modules.md) are
  provisional until `apps/core` exists; boundary changes require a new ADR.
