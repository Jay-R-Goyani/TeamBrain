# Core Modules

> **Implementation status (end of M6):** all modules exist with declared, test-enforced
> boundaries. Everything except `people` has code (people and expert discovery live in `graph`). Boundary changes are recorded as
> ADRs ([0005](../adr/0005-indexing-search-answers.md) for M4, [0006](../adr/0006-knowledge-graph-storage.md) for
> the M5 knowledge graph). `documents::graph` is a named interface like `documents::indexing`: system reads for
> graph extraction, usable by the `graph` module only; `documents::sensitive` likewise serves the
> `sensitive` module only (indexed text for the scanner, the findings tables).

`apps/core` is a single Spring Boot application structured with
[Spring Modulith](https://spring.io/projects/spring-modulith). Every direct
sub-package of `com.teambrain` is a module.

## Modules

| Module | Responsibility | May depend on | Status |
|--------|----------------|---------------|--------|
| `shared` | Small shared utilities with no TeamBrain dependencies. Kept deliberately thin | — (nothing) | `Clock` bean, `ModelHttp` (model provider HTTP), `RateLimiter` (Redis) |
| `platform` | Technical API foundation: API base path, ping endpoint, error handling, HTTP security | — (nothing) | **Implemented (M1-C, security M2)** |
| `identity` | Map authenticated users to TeamBrain principals; resolve groups and external identities (Google, Atlassian, Slack, GitHub) | `shared` | **M1–M3:** tenants, users/groups import; source identities, memberships and mapping; recursive membership query; `AccessChange` events |
| `permissions` | ACL model, principals, the access rules, principal cache | `identity`, `shared` | **M3:** `Principal`, `Acl`, `AccessPrincipals` (`principalsOf`, `groupsOf`), Redis cache + invalidation, `AccessPolicy` |
| `documents` | Canonical document and chunk model, object storage, lifecycle; the only document read API | `permissions`, `shared` | **M1–M3:** version-guarded store, S3 content, `DocumentChanged` → Kafka; `DocumentAccess` (`visibleDocuments`, `canRead`) |
| `connectors` | Source integrations: sync content and permissions, track sync state | `documents`, `permissions`, `identity`, `shared` | **M1–M2:** SPI (named interface `spi`), engine (incremental/reconcile, sweeps), OAuth, webhooks, scheduler, locks, secrets; Kayzen, handbook, Google Drive, Confluence, Jira, Slack |
| `indexing` | Extraction, chunking, embeddings; the indexing queue and workers | `documents`, `documents::indexing`, `shared` | **M4:** `IndexingService`, `Embeddings`, Tika `ContentExtractor`, `Chunker`, workers |
| `search` | Hybrid retrieval with permission filtering, ranking, reranking | `permissions`, `documents`, `indexing`, `identity`, `shared`, `platform` | **M4:** `SearchService` (keyword + vector, RRF, reranker, late checks, snippets, preview, suggestions, facets), search API |
| `graph` | Knowledge graph and Expert Finder: entities (incl. incidents), relationships, evidence; extraction worker; graph, exploration and expert APIs | `documents`, `documents::graph`, `identity`, `permissions`, `search`, `shared`, `platform` | **M6:** rule-based `Extractor`, `GraphProcessing` (worker, retries, reprocess), `KnowledgeGraph` (entity search/detail, related projects, chat context), `ExpertFinder`; every read checks the evidence's documents ([knowledge-graph.md](knowledge-graph.md)) |
| `answers` | Grounded answer generation with citations | `search`, `graph`, `permissions`, `shared`, `platform` | **M4:** `AnswerService`, model providers, prompt fences, injection guard, citation validation, conversations, feedback, answer API (incl. SSE) |
| `people` | People and expertise search from authorized signals | `permissions`, `identity`, `documents`, `shared`, `platform` | Declared, empty |
| `agents` | Bounded tool-using runs (deterministic planner, tool registry, limits, cancellation), proposals with hash-bound human approval, simulated execution, agent/action audit | `search`, `graph`, `answers`, `permissions`, `identity`, `audit`, `shared`, `platform` | **M6:** `AgentService`, `ActionService`, `ToolRegistry` + 10 tools, `Planner`, agent API; may not depend on `documents` ([agents.md](agents.md), [ADR 0007](../adr/0007-agents-and-approved-actions.md)) |
| `audit` | Append-only record of queries, results, answers, and actions | `identity`, `permissions`, `shared` | **M3:** `AuditLog` (`audit_event`): identity links, user status, revocations, cross-tenant attempts, admin actions |
| `sensitive` | Sensitive-data findings: the workers' internal API (indexed text out, findings in; role and client `teambrain-worker`), removal of a deleted document's findings, the findings overview for workspace admins | `documents`, `documents::sensitive`, `audit`, `shared`, `platform` | **Implemented:** `SensitiveFindings`, worker API, deletion listener; data in `documents::sensitive` ([sensitive data](../security/sensitive-data.md), [ADR 0010](../adr/0010-sensitive-data-worker.md)) |
| `admin` | Admin-facing APIs: connector config, policies, sync health, workspace admin (graph, agents, audit, sensitive data) | `connectors`, `connectors::spi`, `documents`, `permissions`, `audit`, `identity`, `indexing`, `graph`, `agents`, `sensitive`, `shared`, `platform` | **M1–M6:** connector + identity + permission-debugging + audit + indexing admin API (Keycloak `teambrain-admin`), OAuth callback, webhook endpoint; `seed`/`ingest` tasks; workspace admin API incl. `/workspace/agents` and `/workspace/audit` |

"Declared, empty" means the package exists with a `package-info.java` declaring the
module and its allowed dependencies, but has no classes yet. `documents` gained
`permissions` as an allowed dependency in M1 because it stores `Acl` values.

### Relation to other common names

The M1-C brief suggested example names. They map onto the established plan like
this, so the existing names were kept:

| Suggested | Covered by |
|-----------|------------|
| identity | `identity` |
| organization | `identity` (groups, org structure), `people` (expertise) |
| knowledge | `documents` |
| connectors | `connectors` |
| ingestion | `connectors` (fetching) + `indexing` (parse/embed/index) |
| search | `search` |
| answer | `answers` |
| governance | `permissions` (access), `audit` (record), `admin` (policy) |
| common | `shared` (domain-neutral types) + `platform` (technical API foundation) |

## Dependency rules

- `permissions` owns the access rules and principals; `documents.DocumentAccess` applies them and
  is the **only** way to read documents (`Documents` has write methods only, verified by
  `PermissionArchitectureTests`). `search`, `answers`, `people`, and `agents` must use it; none of
  them implement their own access logic. See [permissions.md](permissions.md).
- `answers` and `agents` may **not** depend on `documents`. They can only see content that
  `search` and `graph` have already authorized.
- `connectors` must not call `search` or `answers`; it publishes events instead.
- No module depends on `admin`.
- `shared` and `platform` depend on nothing.
- Cyclic module dependencies are not allowed.

## How boundaries are enforced

1. **Allowed dependencies are declared** in each module's `package-info.java`:

   ```java
   @ApplicationModule(allowedDependencies = {"search", "permissions", "shared", "platform"})
   package com.teambrain.answers;
   ```

   `allowedDependencies = {}` means *no* dependencies are allowed (verified by a
   test). Without the annotation a module could depend on anything, so every
   module declares one.

2. **Only the top-level package is a module's API.** Sub-packages (for example
   `platform.internal`) are internal. Spring Modulith rejects any access to them
   from another module. Classes are also package-private wherever possible, so the
   Java compiler blocks most such access before Modulith even runs.

3. **`ModularityTests`** (`apps/core/src/test/java/com/teambrain/`) runs
   `ApplicationModules.of(TeamBrainApplication.class).verify()` on every
   `make app-test` / `make app-build`. The build fails on:
   - dependencies not listed in `allowedDependencies`;
   - access to another module's internal packages;
   - cycles between modules.

   It also asserts that the expected set of modules is detected, so a module
   disappearing through a package rename is caught.

4. **`ModuleBoundaryEnforcementTests`** proves the verification really fails, using
   deliberately broken fixtures in the `archfixtures` test package: internal access,
   an undeclared dependency, a cycle, plus one valid structure as a control. A
   misconfigured check that never fails would otherwise look exactly like a clean
   architecture.

5. **Generated documentation:** `ModularityTests` writes PlantUML component
   diagrams and module canvases to `apps/core/build/spring-modulith-docs/` (not
   committed).

Run only the boundary checks with `make app-modules`.

## Python workers

Workers live in `workers/`: they consume core's Kafka events and call core's internal API
(`/api/v1/internal/**`, role and client `teambrain-worker`). They are stateless with respect to
permissions: they process content handed to them and return results; they never decide or change
visibility.

| Worker | Responsibility | Status |
|--------|----------------|--------|
| parsing | Convert raw files to text and structure | Planned |
| embedding | Produce chunk embeddings | Planned |
| reranking | Rerank candidate chunks for a query (candidates are already authorized) | Planned |
| sensitive-data | Detect secrets and personal data; findings for workspace admins | **Implemented** ([workers/sensitive-data](../../workers/sensitive-data/README.md)) |
| evaluation | Run offline retrieval, answer-quality, and permission-leak evals | Planned |

## Separate applications

`apps/slack-bot` and `apps/mcp-server` are planned as separate deployables that talk
to core over its APIs. They are front ends only and hold no content or permission
logic. See [overview.md](overview.md).
