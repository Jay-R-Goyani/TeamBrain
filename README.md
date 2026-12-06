# TeamBrain

**Permission-aware search and Q&A over a company's Slack, Google Drive, Confluence and Jira.**
The language model never sees a document the person asking couldn't open themselves, so it can't
leak one into an answer.

[![CI](https://github.com/Jay-R-Goyani/TeamBrain/actions/workflows/ci.yml/badge.svg)](https://github.com/Jay-R-Goyani/TeamBrain/actions/workflows/ci.yml)

| An engineer asks for the salary bands… | …and HR asks the same question |
|---|---|
| ![The engineer gets "couldn't find enough information"](docs/images/permissions-engineer.png) | ![HR gets the salary bands, cited](docs/images/permissions-hr.png) |

The salary document is HR-only. For the engineer it is filtered out *inside the retrieval query*,
before ranking and before any text reaches the model.

## The problem

Retrieval-augmented assistants usually index everything and filter afterwards. Every place that
happens is a leak: top-k computed over documents you can't read, snippets and titles in search
results, facet counts, the model's context window, "who knows about X?" answers built from private
threads, and agent tools that read on your behalf. Permissions also change after indexing — someone
leaves a channel, a Drive file is unshared — and a copied ACL goes stale.

## How TeamBrain handles it

- **The ACL check is part of the search SQL.** Documents carry their source ACL as principals
  (users, source accounts, groups including nested ones). Keyword (PostgreSQL full-text) and vector
  (pgvector HNSW) retrieval both run with `acl ?| principals_of(user)` in the same statement, so an
  unreadable chunk never leaves the database. One store, no second copy of the ACLs to drift.
- **A late check before content is used.** If a document's permissions are older than 10 minutes, the
  source is asked again (200 ms budget); it can only narrow access. Unknown or unverifiable means deny.
- **Answers are checked, not trusted.** Retrieved passages are fused with reciprocal rank fusion,
  reranked and fenced; the model's answer is validated sentence by sentence: invented citations
  removed, citations that don't match their passage dropped or moved, unsupported sentences and
  figures deleted. Only sentences that pass are streamed. Answers are hidden again if any source is
  later revoked.
- **The knowledge graph obeys the same rule.** People, projects, services and incidents are extracted
  from documents; a fact is only as visible as the evidence behind it, so "who knows Kafka?" never
  draws on a private thread you can't read.
- **Agents propose, people approve.** Tool-using agents run as the user with step, time and rate
  limits. Write actions (create a Jira issue, draft a Slack message) need approval of the SHA-256 of
  the exact payload; a guarded update makes execution at-most-once.
- **Same rules from any MCP client.** The [MCP server](apps/mcp-server/README.md) is a thin adapter
  that calls the API with the user's own token; it makes no access decisions of its own.
- **Secrets and PII are flagged.** A Python [worker](workers/sensitive-data/README.md) consumes
  document changes from Kafka and reports pasted keys and personal data to workspace admins, without
  storing the values.

Design write-ups: [permissions](docs/architecture/permissions.md) ·
[search and answers](docs/architecture/search-and-answers.md) ·
[knowledge graph](docs/architecture/knowledge-graph.md) · [agents](docs/architecture/agents.md) ·
[decision records](docs/adr/).

## Results

Full detail, method and caveats: [docs/results.md](docs/results.md).

| What | Result |
|------|--------|
| Permission leaks, property-based suite (~19,200 randomized user × document checks) | **0 leaks, 0 wrong denials** |
| Independent permission oracle (400,000 user × document pairs) | **0 mismatches** |
| Mutation testing: permission bugs injected into production code | **12 / 12 caught** |
| Hybrid search page, 20k docs / 40k chunks (p50 / p95) | 127 / 172 ms |
| Search throughput after fixing a lock contention bug (25 concurrent users) | 20 → 315 req/s |
| Held-out evaluation: 72 questions over the real GitLab handbook (4,206 pages), never tuned against | Semantic Recall@10 **0.95**, MRR 0.91; hybrid MRR **0.74**; answers **42 / 60 correct**; 11 / 12 unanswerable questions refused |
| Keyword search on that 59k-chunk index, after fixing a query-plan bug the held-out run exposed (p50 / p95) | 5,267 / 18,077 ms → **122 / 235 ms** |
| Security reviews (3 rounds) | 1 P0, 4 High, 11 P1 found; all fixed with regression tests |

The held-out run is the honest number: on real data hybrid ranking is *worse* than semantic search
alone (common words dominate the keyword side), and long pages sometimes lose the paragraph with the
answer. Failure analysis: [evaluation](docs/architecture/evaluation.md#held-out-evaluation-on-real-data-gitlab-handbook-heldout-v1).

## Screenshots

| | |
|---|---|
| ![Answer with numbered citations](docs/images/answer-with-citations.png) Grounded answer with citations | ![Expert finder with evidence](docs/images/expert-finder.png) Expert Finder: every claim links to its evidence |
| ![Proposed Jira action awaiting approval](docs/images/approved-action.png) An agent's proposed action, awaiting approval | ![Request trace with model call timings](docs/images/request-trace.png) Admin → Requests: every request traced down to the model call |
| ![Sensitive-data panel listing a document with an AWS key and a card number](docs/images/sensitive-data.png) Sensitive data found by the worker (types and counts, never the values) | |

Regenerate them from the running stack with `make docs-screenshots`.

## Architecture

```
   Web app (React)        MCP clients (desktop apps, IDEs)
        │                          │  stdio
        │ OIDC (PKCE)       apps/mcp-server (Python) ── device-flow login
        └──────────────┬───────────┘  user's own token
                       ▼
     ┌──────────────────────────────────────────┐
     │  core — Spring Boot modular monolith     │◄──── Keycloak (OIDC, groups, roles)
     │  connectors · identity · permissions ·   │
     │  indexing · search · answers · graph ·   │──── Ollama or any OpenAI-compatible API
     │  agents · audit · observability          │
     └───┬──────────────┬─────────────┬─────────┘
         │              │             │ outbox → connector.changes
  PostgreSQL 17     Redis 8        Kafka 4 ──────► workers/sensitive-data (Python)
  + pgvector        principal      (per-document        reads indexed passages, reports
  + full-text       cache, rate    ordering)            findings over the core API
  + graph, audit    limits
         │
     SeaweedFS (S3 API): raw and extracted document bodies
```

Why each piece is there, and what to cut first if it had to shrink:
[ADR 0011](docs/adr/0011-infrastructure-footprint.md). Module boundaries are enforced by tests
([ADR 0001](docs/adr/0001-modular-monolith.md)).

| Area | Technology |
|------|------------|
| Core | Java 25, Spring Boot 4, Spring Modulith, Flyway |
| Search | PostgreSQL 17 full-text + pgvector 0.8 (HNSW), reciprocal rank fusion |
| Models | Ollama locally (nomic-embed-text, qwen3-coder:30b) or any OpenAI-compatible API |
| Web | React 19, TypeScript, Vite, TanStack Query, Tailwind |
| Python | MCP server (official `mcp` SDK), sensitive-data worker (Kafka consumer), demo-company generator |
| Identity | Keycloak (OIDC, PKCE, device flow, service accounts) |
| Ops | Docker Compose, Caddy TLS, OpenTelemetry, Prometheus, Tempo, Grafana, GitHub Actions |
| Tests | JUnit 5, Testcontainers, jqwik, Vitest, Playwright, pytest |

## Status

**Works today (v0.7):** six connectors, permission enforcement on every read, hybrid search, grounded
answers, knowledge graph and Expert Finder, agents with approved actions, MCP server, sensitive-data
worker, workspace admin, request tracing, single-host deployment with TLS and backups.
The MCP server and the worker were also run end to end against the local stack: a real device-flow
sign-in through Keycloak, tools called over stdio, and a planted test document detected after travelling
through the outbox, Kafka and the worker.

**Verified against real accounts:** Slack (a real workspace, 30 channels). **Not yet:** Google Drive,
Confluence and Jira run against fakes built from their published API specs; hosted (non-Ollama)
models; more than one core instance. **Not built:** the Slack bot. Details: [docs/results.md](docs/results.md);
history: [CHANGELOG.md](CHANGELOG.md).

## Run it locally

Needs Docker (≥ 4 GB memory), JDK 25, Python 3.11+, Node.js LTS, and optionally Ollama.

```sh
cp .env.example .env      # dev placeholders; set TEAMBRAIN_DEMO_PASSWORD
make infra-up             # PostgreSQL, Redis, Kafka, SeaweedFS, Keycloak (waits until healthy)
make seed                 # generate the demo company, migrate, load users/groups into Postgres + Keycloak
make ingest               # connect and sync the demo data
make app-run              # core API on 127.0.0.1:8080
make web-dev              # web app on http://localhost:5173
```

Then follow the [demo script](docs/demo.md). `make test` runs the Java, Python and web unit tests
(Java tests start their own containers); `make e2e` runs the browser journeys; `make help` lists
everything. Connecting your own Slack, Drive, Confluence or Jira: [docs/connectors](docs/connectors/README.md).

## Repository

```
apps/core          Spring Boot modular monolith (the API)
apps/web           React web app (employee chat, search, people, graph, workspace admin)
apps/mcp-server    MCP server (Python)
workers/           Python Kafka consumers (sensitive-data)
kayzen/            Deterministic demo-company generator (Python)
evals/             Evaluation datasets and load test
infra/             Docker Compose, Keycloak realm, single-host deployment, observability stack
docs/              Architecture, ADRs, results, operations, security, connector setup
```

## How it was built

I designed the architecture and the permission model and decided what to measure; an AI coding assistant
drafted much of the code, tests and documentation under that direction
([conventions](docs/development-conventions.md#ai-coding-assistants)). The claims above rest on the
test suites and measurements in [docs/results.md](docs/results.md), not on review alone.
