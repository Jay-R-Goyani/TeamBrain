# Employee API

Contract: [`openapi.json`](openapi.json) (OpenAPI 3.1, exported from the running app). Interactive
docs while the app runs: `http://127.0.0.1:8080/swagger-ui.html`; raw: `/v3/api-docs`. The web app's
TypeScript types are generated from this file (`cd apps/web && npm run gen:api` → `src/api/schema.d.ts`), and
CI fails if they drift.

## Authentication and tenant

Every endpoint needs a Keycloak access token: `Authorization: Bearer <token>`. The API takes the
tenant from the token's `tenant` claim and the user from its `sub`. No request parameter or body
field can name another tenant or user. A token that maps to no active TeamBrain user gets **403**.

Local token for an Kayzen user: `USER_EMAIL=aditya.shanker@kayzen.tech make -s user-token`.

The [MCP server](../../apps/mcp-server/README.md) calls this API with the signed-in user's own token
(Keycloak client `teambrain-mcp`); it gets exactly that user's access.

## Endpoints

| Method + path | Purpose |
|---------------|---------|
| `GET /api/v1/me` | Signed-in user and tenant |
| `GET /api/v1/search?q=&source=&type=&updatedAfter=&updatedBefore=&author=&page=&size=&offset=` | Hybrid search over readable documents. `q` 1–500 chars, `size` ≤ 25, `page` ≤ 100. Pass the previous page's `nextOffset` as `offset` for the next page. `mode` says whether vector search ran (`hybrid`) or not (`keyword`) |
| `GET /api/v1/search/suggest?q=` | Up to 8 titles of readable documents (q ≥ 2 chars) |
| `GET /api/v1/search/filters` | Sources, types and authors present in readable documents |
| `POST /api/v1/search/feedback` | `{query, documentId?, rating, reason?}`; the query is stored as a hash |
| `GET /api/v1/documents/{id}?passage=&q=` | Preview: metadata, passages, highlights. Re-checks access every call. **404 when missing or not readable** (indistinguishable) |
| `POST /api/v1/answers` | `{question, conversationId?}` → `{conversationId, messageId, status, text, citations[], model, latencyMs}` |
| `POST /api/v1/answers/stream` | Same, as Server-Sent Events (below) |
| `GET /api/v1/conversations?limit=` | The caller's conversations, newest first (`limit` 1–100, default 30) |
| `GET /api/v1/conversations/{id}` | Messages; answers citing anything no longer readable are hidden |
| `DELETE /api/v1/conversations/{id}` | Delete one of the caller's conversations |
| `GET /api/v1/answers/{messageId}/citations/{n}` | One citation, if its document is still readable |
| `POST /api/v1/answers/{messageId}/feedback` | `{rating, reason?, comment?}` (comment ≤ 500 chars) |

Answer `status`: `ANSWERED` (text with `[n]` markers matching `citations[].n`),
`INSUFFICIENT_EVIDENCE` (honest "not enough information" reply, no citations), `ERROR` (model
unavailable).

### Streaming protocol

`POST /api/v1/answers/stream` with `Accept: text/event-stream`:

```
event:stage   data:{"stage":"retrieving"}
event:stage   data:{"stage":"generating"}
event:delta   data:{"text":"The daily allow"}        (raw model text, a draft; repeated)
event:answer  data:{...same body as POST /answers}  (validated: replaces the draft)
event:error   data:{"status":404,"detail":"conversation not found"}
```

## Knowledge graph and experts (M6)

| Method + path | Purpose |
|---------------|---------|
| `GET /api/v1/experts?q=&limit=` | People who may help with a topic, ranked by evidence the caller can read: `{query, topics, experts[{personId, name, title, team, email, strength, score, reasons[{text, kind, documentId, title, source, docType, passage, updatedAt}], related}], insufficient, message}` |
| `GET /api/v1/graph/entities?q=&type=&limit=` | Entities (`PERSON`, `TEAM`, `PROJECT`, `SERVICE`, `TECHNOLOGY`, `TOPIC`, `DECISION`) whose name matches, that the caller can see |
| `GET /api/v1/graph/entities/{id}` | One entity, its relationships, each with strength and readable evidence; 404 when missing or not visible |
| `GET /api/v1/graph/entities/{id}/related` | Projects and services related to this one, with the reasons |
| `GET /api/v1/graph/entities/{id}/graph?depth=&maxNodes=` | The entity's neighbourhood (nodes, typed edges with strength), 1–2 hops, ≤ 60 nodes; 404 when not visible |
| `GET /api/v1/workspace/graph`, `POST /api/v1/workspace/graph/reprocess` | Graph processing status and full reprocessing (workspace admins) |

Answers gain `experts` for people questions ("who knows Kafka?"). Details:
[knowledge-graph.md](../architecture/knowledge-graph.md).

## Workspace administration

For a company's own admins: Keycloak realm role `teambrain-workspace-admin` **and** an active
TeamBrain user. The workspace is always the token's `tenant`; there is no tenant parameter, and
connectors or users of another workspace answer 404. (The global `teambrain-admin` operator API
under `/api/v1/admin/**` is separate and not part of this contract.)

| Method + path | Purpose |
|---------------|---------|
| `GET /api/v1/workspace/overview` | Workspace name and demo flag, user and group counts, sources by health, documents indexed/pending/failed, chunks and embedded chunks, last successful sync, failed syncs in 24 h, models |
| `GET /api/v1/workspace/integrations` | What can be connected: `status` available / unavailable / coming_soon, `authModes`, and the form `fields` (`type` text/list/select, `secret`, `mode` = the auth mode a field belongs to) |
| `GET /api/v1/workspace/connectors` | Connected sources: `status` connected / syncing / failed / needs_authorization / reauthorization_required / disabled, `account`, last sync, error, documents live/indexed/failed, last run |
| `POST /api/v1/workspace/connectors` | `{type, name?, config, secrets}` (`config.authMode` when there are several). Returns `{connector, authorizeUrl}`: send the browser to `authorizeUrl` for OAuth sources; other sources start syncing at once. Sample data and the handbook take their paths from the server, never the request |
| `POST …/connectors/{id}/authorize` · `POST …/{id}/sync` · `PATCH …/{id}` `{name?, enabled?}` · `DELETE …/{id}` · `GET …/{id}/runs` | Re-authorize, sync now, rename/pause, disconnect (its documents are removed), recent syncs |
| `GET /api/v1/workspace/usage?days=30` (1–90) | AI usage: model calls, prompt and completion tokens, active users, per model (with how many calls were estimated); no content |
| `GET /api/v1/workspace/users?q=` · `GET /api/v1/workspace/groups` · `PUT /api/v1/workspace/users/{id}/status` | People (synchronized from the identity provider) with their groups; groups with member counts; disable/enable someone (not yourself) |
| `GET /api/v1/workspace/sensitive-findings?limit=100` (1–200) | What the sensitive-data worker found: documents scanned and with findings, last scan, then documents (highest severity first) with `source`, `severity`, `findings[{type, category, severity, count, passages, inTitle}]`; `title` and `url` only when `readable` (the admin can open the document). Never the matched values ([sensitive data](../security/sensitive-data.md)) |

`GET /api/v1/me` also returns `workspaceName`, `demo` (the workspace holds generated sample data)
and `admin` (the caller administers it). `PATCH /api/v1/conversations/{id}` `{title}` renames one
of the caller's conversations. Citations carry `docType` and `updatedAt`.

## Errors

RFC 9457 problem details (`{"status":…,"title":…,"detail":…}`): 400 invalid input, 401 no/invalid
token, 403 token is not a TeamBrain user (unknown or disabled user, suspended workspace, token of a
client other than the web app), 404 not found **or not readable**, 429 rate limit (search
120/min, answers and agent runs 20/min per user) or the model is busy (all model slots taken), 500
with an `errorId` equal to the request's `X-Request-Id` (no internals). Every response carries
`X-Request-Id`.

Admin APIs (`/api/v1/admin/**`) need the role `teambrain-admin` in a token of the admin client
(`teambrain.auth.admin-clients`, default `teambrain-admin-cli`).

They are documented in
[connectors.md](../architecture/connectors.md#admin-api), [permissions runbook](../runbooks/permissions.md)
and [search-and-answers runbook](../runbooks/search-and-answers.md).

The Python workers' internal API (`/api/v1/internal/**`) needs the role `teambrain-worker` in a token
of the worker client (`teambrain.auth.worker-clients`, default `teambrain-worker`); it is documented in
[workers/sensitive-data](../../workers/sensitive-data/README.md#core-api).

## Agent and approved actions (M6)

| Method + path | Purpose |
|---------------|---------|
| `POST /api/v1/agent/tasks` | `{request, conversationId?}` → the answer body plus `taskId`, `activities[{text,status}]`, `actions[]` |
| `POST /api/v1/agent/tasks/stream` | Same as SSE: `task {taskId}`, `activity {text,status}`…, `stage`, `delta`…, then `answer`, `cancelled` or `error`. The chat uses this for every message; plain questions are answered exactly as by `/answers` |
| `GET /api/v1/agent/tasks/{id}` | The caller's run: status, activities, steps (tool, status, content-free summary, duration), proposals |
| `POST /api/v1/agent/tasks/{id}/cancel` | Stop a running task of the caller (202) |
| `GET /api/v1/agent/tools` | Tool catalogue: name, description, risk (`read` / `propose`), input, timeout |
| `GET /api/v1/agent/actions?conversationId=` | The caller's proposals in a chat; without `conversationId`, those awaiting their decision |
| `GET /api/v1/agent/actions/{id}` | One action; 404 unless it is the caller's (workspace admins see their tenant's) |
| `PUT /api/v1/agent/actions/{id}/payload` | `{payload}`: edit while awaiting approval; the hash changes |
| `POST /api/v1/agent/actions/{id}/approve` | `{payloadHash}`: approve exactly that payload and execute (simulated); 409 with `action` if changed, decided or expired |
| `POST /api/v1/agent/actions/{id}/reject` / `…/cancel` | Decide |
| `GET /api/v1/workspace/agents`, `GET /api/v1/workspace/audit?category=` | Workspace admins: run and action counts, limits; the audit trail (`all`, `agent`, `action`, `security`, `scanner`: the sensitive-data worker's document reads, left out of `all`) |

Action shape: `{id, taskId, conversationId, messageId, type, label, targetSystem, risk, title, reason,
impact, payload, payloadHash, evidence[{documentId,title}], status, approvedBy, approvedAt, executedAt,
executionMode, result, error, expiresAt, createdAt, updatedAt, canDecide}`. Statuses: `awaiting_approval`,
`approved`, `executing`, `completed`, `rejected`, `cancelled`, `failed`, `expired`. Details:
[agents.md](../architecture/agents.md).
