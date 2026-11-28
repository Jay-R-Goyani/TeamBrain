# Project Progress

- **Current milestone:** M1 — Foundation
- **Current stage:** M1-A — Repository foundation
- **Last updated:** 2026-11-28

Status values: `NOT STARTED` · `IN PROGRESS` · `DONE` · `BLOCKED`

> The milestone titles and stage breakdown below beyond M1-A are a provisional
> outline. Reconcile them with the project plan and update this file if they differ.

## Milestones

| # | Milestone | Scope (summary) | Status |
|---|-----------|-----------------|--------|
| M1 | Foundation | Repository, local infrastructure, core app skeleton, CI | IN PROGRESS |
| M2 | Identity and permission model | Keycloak integration, principals, ACL model, authorization API | NOT STARTED |
| M3 | Ingestion and connectors | Acme synthetic data, document model, first connectors with permission sync | NOT STARTED |
| M4 | Indexing and permission-aware search | Python parsing/embedding workers, pgvector + full-text hybrid search, people search | NOT STARTED |
| M5 | Grounded answers | Spring AI answer generation with citations, reranking | NOT STARTED |
| M6 | Web and admin apps | React + TypeScript end-user and admin front ends | NOT STARTED |
| M7 | Agents, Slack and MCP | Approved actions, Slack bot, MCP server | NOT STARTED |
| M8 | Evaluation, hardening and demo deployment | Eval suite incl. permission-leak tests, sensitive-data handling, AWS demo | NOT STARTED |

## M1 stages

| Stage | Description | Status |
|-------|-------------|--------|
| M1-A | Repository foundation | IN PROGRESS |
| M1-B | Local infrastructure with Docker Compose (`make up` / `make down`) | NOT STARTED |
| M1-C | Core application skeleton and CI (provisional) | NOT STARTED |

## M1-A — Repository foundation

### Completed work

- Repository layout with placeholder READMEs: `apps/`, `workers/`, `acme/`, `infra/`,
  `evals/`, `docs/runbooks/`.
- `README.md` with goals, architecture, stack, structure, prerequisites, status,
  security principles, and commands.
- Architecture docs: [overview](architecture/overview.md),
  [modules](architecture/modules.md).
- [ADR 0001 — Modular monolith](adr/0001-modular-monolith.md).
- [Development conventions](development-conventions.md).
- [Learning log — week 01](learning-log/week-01.md).
- `.gitignore`.
- `Makefile` with `help` (working) and `up`, `down`, `seed`, `test`, `eval`
  (fail with a clear "not implemented" message).

### Pending work

- Review of this scaffold by the project owner.
- Initial commit.

### Verification results

Checks run on 2026-11-28:

| Check | Result |
|-------|--------|
| `make help` lists all six targets and exits 0 | Pass |
| `make up`, `down`, `seed`, `test`, `eval` each print "NOT IMPLEMENTED" and exit non-zero | Pass |
| All relative Markdown links resolve to existing files | Pass |
| `.gitignore` ignores sample build/cache/secret paths | Pass |
| `.gitignore` does not ignore sample source, test, migration, and doc paths | Pass |
| No secrets or `.env` files in the repository | Pass |

## M2–M8

Not started. Completed work, pending work, and verification results will be added
when each milestone begins.
