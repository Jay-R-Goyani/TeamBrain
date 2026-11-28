# Learning Log — Week 01

- **Week of:** 2026-11-23
- **Milestone:** M1-A — Repository foundation

## What was done

- Created the repository skeleton, documentation, `.gitignore`, `Makefile`, and
  milestone tracker.
- Recorded the first architecture decision:
  [ADR 0001 — Modular monolith](../adr/0001-modular-monolith.md).

## Concepts to study this week

- **Spring Modulith:** how modules are detected from packages, how
  `ApplicationModules.verify()` enforces boundaries, and event publication between
  modules.
- **Permission-aware retrieval:** why filtering must happen inside the retrieval
  query (pre-filtering) rather than after ranking, and how ACLs propagate from
  documents to chunks.
- **Hybrid search in PostgreSQL:** pgvector similarity search combined with
  `tsvector` full-text search, and ways to merge the two rankings (e.g. reciprocal
  rank fusion).
- **Architecture Decision Records:** when a decision deserves an ADR.

## Decisions and their reasons

- Modular monolith over microservices: consistency of permission enforcement and
  low operational cost matter more than independent scaling at this stage.
- Unimplemented `make` targets fail loudly instead of printing success, so nobody
  mistakes a placeholder for a working command.

## Open questions

- Which component owns the mapping between a Keycloak user and their identities in
  each source system (Google, Atlassian, Slack, GitHub)?
- How fresh must permission sync be before content is hidden as "stale"?
- Which build tool layout for `apps/core` (single Gradle project vs. multi-project)?

## Notes

_Add personal notes, links, and takeaways here._
