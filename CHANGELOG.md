# Changelog

Milestones, newest first. Measurements behind each one: [docs/results.md](docs/results.md).

## Unreleased

- CI: the compose validation step now resolves the example env file (it had failed on every push).
- Docs: measured results consolidated into `docs/results.md`; this changelog replaces the internal
  progress log.

## v0.6 — Knowledge graph, agents and approved actions (2026-11-29 to 2026-12-05)

- Knowledge graph in PostgreSQL: people, teams, projects, services, technologies, decisions and
  incidents, each relationship backed by evidence; a fact is only as visible as its evidence.
- Expert Finder with transparent evidence ("who knows Kafka?").
- Bounded tool-using agents (10 tools, run as the user) with step limits, timeouts, cancellation and
  audit.
- Approved actions: approval bound to the SHA-256 of the exact payload and to the requester;
  at-most-once execution under concurrent approvals. Jira issue creation can run live
  (`action-mode: live`, tested against a fake Jira, not yet a real one); Slack drafts are simulated.
- Directory import and just-in-time provisioning, OCR for scanned documents, multilingual embeddings
  by configuration, per-connector source keys.
- Request tracing with OpenTelemetry down to each model call; Prometheus alerts, Tempo, Grafana.
- Release hardening: 1 P0 and 11 P1 issues fixed; container images, single-host deployment with
  Caddy TLS, backup/restore and smoke scripts.

## v0.5 — Answers MVP (2026-11-28 to 2026-11-29)

- Grounded answers with validated citations, streaming of checked sentences only, conversations,
  feedback; answers hidden again if any document shown to the model is later revoked.
- Chat-style web app, workspace admin area, curated demo content, two-tenant evaluation.
- Slack connector verified against a real workspace.

## v0.4 — Indexing and permission-aware search (2026-11-28)

- Tika extraction, heading-aware chunking, embeddings (Ollama or OpenAI-compatible).
- Hybrid search: PostgreSQL full-text + pgvector HNSW, fused with reciprocal rank fusion, reranked,
  late-checked per result.
- Evaluation suite with retrieval, answer and security metrics; deterministic CI gate.

## v0.3 — Permissions you can prove (2026-11-28)

- Effective principals with nested groups (one recursive SQL statement), Redis cache with
  generation counters, early filter in SQL plus a late check against the source for stale documents.
- Property-based leak suite, independent oracle, mutation testing of the permission code.

## v0.2 — Real connectors (2026-11-28)

- Google Drive, Confluence, Jira and Slack connectors with OAuth, source identities, permission sync,
  webhooks and reconciliation.

## v0.1 — Foundation (2026-11-28)

- Spring Boot modular monolith with enforced module boundaries, Flyway schema, Docker Compose
  infrastructure, Keycloak, connector SPI and sync engine, deterministic demo-company generator, CI.
