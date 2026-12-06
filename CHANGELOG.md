# Changelog

Milestones, newest first. Measurements behind each one: [docs/results.md](docs/results.md).

## v0.7 — MCP server and the first Kafka consumer (2026-12-06)

- MCP server (Python, `apps/mcp-server`): search, cited answers, documents, experts and the knowledge
  graph from any MCP client, as the signed-in user via the OAuth device flow; read-only by design.
- Sensitive-data worker (Python, `workers/sensitive-data`): consumes `connector.changes`, scans indexed
  passages for credentials and personal data with validated detectors, and reports types, counts and
  passage numbers (never values) to a workspace-admin panel ([ADR 0010](docs/adr/0010-sensitive-data-worker.md)).
- Held-out evaluation on the real GitLab handbook (72 questions, never tuned against), with failure
  analysis; it exposed a generic query plan that made keyword search take seconds on a large index,
  now fixed (p50 5,267 → 122 ms).
- `make seed`, `make ingest` and `make app-run` start core with the local profile explicitly (they
  failed on the production guard).
- Why each infrastructure component is there: [ADR 0011](docs/adr/0011-infrastructure-footprint.md).
- CI: compose validation resolves the example env file (it had failed on every push); the web image's
  refuse-to-start check can now fail.
- Measured results consolidated into `docs/results.md`; this changelog replaces the internal
  progress log; README screenshots are scripted (`make docs-screenshots`).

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
