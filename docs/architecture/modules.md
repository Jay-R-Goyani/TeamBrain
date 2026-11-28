# Core Modules

> **Implementation status:** No modules exist yet. This is the **planned** module
> layout for `apps/core`. Module names and boundaries may change; changes that
> affect boundaries should be recorded as ADRs.

`apps/core` will be a single Spring Boot application structured with
[Spring Modulith](https://spring.io/projects/spring-modulith). Each module is a
top-level package with a small public API; internals are package-private and
Spring Modulith's verification tests will fail the build if a module reaches into
another module's internals.

## Planned modules

| Module | Responsibility | Status |
|--------|----------------|--------|
| `identity` | Map authenticated Keycloak users to TeamBrain principals; resolve groups and external identities (e.g. a user's Google, Atlassian, Slack, GitHub ids) | Planned |
| `connectors` | Source integrations (Drive, Confluence, Jira, Slack, GitHub): sync content and permissions, track sync state | Planned |
| `documents` | Canonical document and chunk model, object storage references, lifecycle (create / update / delete) | Planned |
| `permissions` | ACL model, permission sync, the single authorization API used by every read path | Planned |
| `indexing` | Coordinate parsing/embedding via workers, write vectors and full-text index entries | Planned |
| `search` | Hybrid (vector + full-text) retrieval with permission filtering, ranking, reranking | Planned |
| `answers` | Grounded answer generation with citations via Spring AI | Planned |
| `people` | People and expertise search derived from authorized signals | Planned |
| `agents` | Approved action catalogue, execution as the requesting user, approval flow | Planned |
| `audit` | Append-only record of queries, results, answers, and actions | Planned |
| `admin` | Admin-facing APIs: connector config, policies, sync health | Planned |
| `shared` | Small, dependency-free shared types (ids, time, errors). Kept deliberately thin | Planned |

## Planned dependency rules

- `permissions` is the **only** module that decides whether a principal can see a
  document. `search`, `answers`, `people`, and `agents` must call it (directly or via
  a query filter it provides); none of them implement their own access logic.
- `answers` depends on `search` and never queries document storage directly, so it
  can only see content that `search` has already authorized.
- `connectors` publishes events (e.g. "document changed", "permissions changed");
  it does not call `search` or `answers`.
- No module depends on `admin`.
- Cyclic module dependencies are not allowed (enforced by Spring Modulith tests).

## Planned Python workers

Workers live in `workers/` and communicate with core over Kafka. They are stateless
with respect to permissions: they process content handed to them and return results;
they never decide or change visibility.

| Worker | Responsibility | Status |
|--------|----------------|--------|
| parsing | Convert raw files to text and structure | Planned |
| embedding | Produce chunk embeddings | Planned |
| reranking | Rerank candidate chunks for a query (candidates are already authorized) | Planned |
| sensitive-data | Detect secrets and personal data for policy decisions | Planned |
| evaluation | Run offline retrieval, answer-quality, and permission-leak evals | Planned |

## Separate applications

`apps/slack-bot` and `apps/mcp-server` are planned as separate deployables that talk
to core over its APIs. They are front ends only and hold no content or permission
logic. See [overview.md](overview.md).
