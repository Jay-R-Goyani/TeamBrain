# TeamBrain security model

What protects whom, where it is enforced, and which tests prove it. Deeper design:
[permissions](../architecture/permissions.md), [identity and permissions](../architecture/identity-and-permissions.md),
[agents](../architecture/agents.md), [sensitive-data detection](sensitive-data.md); test catalogue:
[security testing](../testing/security-testing.md).

## Principles

1. **The server decides.** Every check below happens in the API, from the verified token. The web
   app hides what you can't use, but nothing depends on it.
2. **Tenant from the token, never from the request.** No endpoint takes a tenant or user id from
   the caller, except the platform admin API and the workers' internal API, which are role- and
   client-gated.
3. **Content exists for a user only through documents they can read.** Search, previews,
   citations, answers, the knowledge graph, the Expert Finder, agent tools, step summaries and
   action payloads are all derived from readable documents and re-checked when shown.
4. **Retrieved content is data, never instructions.** Nothing a document says can choose a tool,
   approve an action or widen access.
5. **Nothing acts without a person.** The agent proposes; only an authenticated human approves,
   bound to the exact payload they saw.

## Authentication

- OpenID Connect against Keycloak: authorization code flow with PKCE (S256) for the web app
  (`teambrain-web`, public client, no direct grants), short-lived access tokens (5 minutes)
  renewed silently, session in the tab's `sessionStorage` (closing the tab ends it).
- The API is a stateless resource server: signature, issuer and expiry are verified on every call.
  Missing or invalid token: 401. CSRF protection isn't needed (no cookies; bearer tokens only).
- **User tokens** count only if issued to a client in `teambrain.auth.user-clients`
  (`teambrain-web`; `teambrain-mcp`, the [MCP server](../architecture/mcp-server.md)'s public
  device-grant client; `teambrain-dev`, a password-grant client for local scripts, is refused in any
  non-local deployment) and only if the user exists, is active, and their tenant is active.
  Every user-facing client gets exactly the same checks: the client only says *how* the user signed
  in, never what they may see.
  Disabling a user or suspending a workspace stops their still-valid tokens immediately.
- **Platform admin** (`/api/v1/admin/**`) needs the realm role `teambrain-admin` *and* a token of a
  client in `teambrain.auth.admin-clients` (`teambrain-admin-cli`, confidential, client
  credentials). The role alone, e.g. in a token from Keycloak's own `admin-cli`, is refused.
- **Workspace admin** (`/api/v1/workspace/**`) needs the realm role `teambrain-workspace-admin`
  and then acts only on the tenant in its own token.
- **Workers** (`/api/v1/internal/**`, the [sensitive-data worker](sensitive-data.md)) need the realm
  role `teambrain-worker` *and* a token of a client in `teambrain.auth.worker-clients`
  (`teambrain-worker`, confidential, client credentials). They read indexed text as a system actor
  (audited per document) and report findings; their token opens no other API.
- Logout ends the Keycloak session (front-channel redirect); if Keycloak is unreachable the local
  session is still removed and the user is told.

Tests: `UserApiTests` (azp, cross-tenant claim, disabled user, suspended workspace, admin client),
`WorkspaceApiTests`, `ConnectorAdminApiTests`, e2e `permissions.spec.ts`.

## Authorization and tenant isolation

- Every tenant-owned table has `tenant_id`, composite keys `(id, tenant_id)`, and foreign keys that
  include the tenant, so a row can't reference another tenant's row even by mistake.
- Every repository query filters by the caller's tenant (and user, for conversations, agent runs and
  proposals). Another tenant's resource and a resource that doesn't exist both answer 404.
- Per-resource ownership: conversations, agent tasks and proposals belong to their user; a
  workspace admin may see and decide on proposals in their workspace, never in another.

Tests: `PermissionLeakPropertyTests` (randomised, ≥ 10,000 checks against an independent oracle),
`KayzenTruthOracleTests`, `GraphApiTests` (cross-company), `AgentApiTests`, `ActionTests`,
evaluation security counters (cross-tenant leak = 0), `KayzenEvaluationTests` (restricted cases).

## Permission-aware retrieval

- Each document carries the source's ACL as principals (users, groups, domain, tenant-wide).
  A user's principals are resolved from source identities and group memberships (cached in Redis
  for 5 minutes, invalidated on change, recomputed from PostgreSQL when Redis is down).
- **Early filter:** every search SQL query includes the ACL predicate, `permission_state =
  'complete'` and not-deleted. Documents with incomplete permissions are quarantined (nobody sees
  them).
- **Late check:** before a document reaches a result, preview, citation, answer or graph fact,
  `DocumentAccess.canRead` re-checks it; if its ACL is older than 10 minutes it asks the source
  (fail closed after 200 ms). Revocation therefore shows within minutes even before the next sync.
- **Stored answers** are re-checked on every view: an answer whose cited *or merely shown* sources
  are no longer readable is hidden entirely. **Proposed actions** are re-checked the same way: a
  viewer who can't read every source of a proposal sees "hidden" and can't approve or edit it.
- **The graph** stores facts with evidence documents; a fact is visible only through visible
  evidence, strength labels are computed from visible evidence only, and an entity whose evidence
  is all hidden doesn't exist for the user (404, not 403).
- Facet counts, typeahead and spelling help see only readable documents (spelling corrections are
  never returned, and a word known only from unreadable documents adds nothing the user can see).

## Secrets and credentials

- **Connector credentials** are encrypted with AES-256-GCM, a random nonce per value, and the row
  (`connector:name`) bound as associated data. The key comes from `TEAMBRAIN_SECRETS_KEY`; rotation
  is supported with `TEAMBRAIN_SECRETS_PREVIOUS_KEYS` (old values re-encrypted on read).
  Secrets are write-only through the API: names are listed, values never returned.
- OAuth `state` is random, stored hashed, single-use and expires in 10 minutes.
- No secrets in the repository (CI runs gitleaks on the history); `.env` files are git-ignored. The
  development key in `.env.example` is public on purpose, and the app refuses to start with it
  outside the local profile, together with other development defaults (`ProductionGuard`).
- Logs carry ids and statuses, never tokens, Authorization headers, question text or document text;
  model and source HTTP errors log host and status only.

## Inputs and resources

- Request bodies validated (Bean Validation; questions ≤ 2,000 characters, page sizes clamped,
  LIKE patterns escaped, no string-built SQL).
- Webhook bodies ≤ 1 MB (413 otherwise) and signature-checked (Slack HMAC with a 5-minute window,
  Atlassian HMAC, constant-time comparison); every rejection looks the same (401).
- Source API responses are capped (32 MB JSON), redirects are followed only on the same host and
  never carry credentials elsewhere, and Atlassian `siteUrl` must be `https://*.atlassian.net`
  (no server-side requests to internal hosts).
- Document extraction runs with size (25 MB), text (2 M characters) and time (60 s) limits.
- Per-user rate limits on search, answers, graph and agents; a per-instance limit on concurrent
  model calls (HTTP 429 "busy" beyond it).
- Web: strict Content-Security-Policy (scripts from self only), `X-Frame-Options: DENY`,
  `nosniff`, HSTS at the TLS proxy, links to sources restricted to http(s).

## Prompt injection

Enterprise documents are untrusted. Defences, in order:

1. **No authority from content.** Tool selection is a deterministic planner over the user's own
   request; tools take ids only from earlier tool results; the model writes the answer and nothing
   else. Actions are proposed only when the *request* is an instruction to create one ("Create a Jira
   task…"), never because a document or a question mentions Jira.
2. **Fenced prompt.** Rules are only in the system message. Each source, and TeamBrain's own notes
   (which repeat names and titles from documents), sit between delimiters with a random per-request
   boundary; delimiter look-alikes are stripped; instruction-like passages are neutralised as
   quoted text.
3. **Output checks.** Sentences repeating a flagged instruction are removed; citations must point at
   provided passages that support the sentence; uncited factual claims and figures not in the
   evidence are dropped; the streamed draft hides what validation would remove.
4. **Authorization is independent of the model.** Even a fully compromised answer can only contain
   what the user could already read.

Tests: `AnswerGuardsTests`, `AnswerServiceTests`, `AgentTests` (seeded injection document),
evaluation `prompt_injection_success = 0`, `KayzenEvaluationTests` prompt-injection cases (no
action, no salary bands, clean proposal payload), e2e `agent.spec.ts`.

## Agents and actions

- Tools are a fixed registry of read-only services (search, retrieve, graph, experts, incidents,
  compare) plus one *propose* tool. No database, shell, code or network tool exists. Each tool runs
  as the user, through the same permission-checked services as the UI, with validated inputs, a
  timeout clamped to the run's remaining budget, and content-free step summaries.
- Hard limits (configurable): tool calls per run, per-tool and per-run timeouts, concurrent runs per
  user (claimed atomically), requests per minute. Users can stop a run; stale runs are failed at
  restart.
- **Actions:** a proposal stores its payload and SHA-256. Approval must name that hash and comes from
  the requester or a workspace admin of the same tenant who can read all of the proposal's sources;
  an edit changes the hash. Approval and execution are guarded single-row state changes (one
  execution under concurrent approvals). Proposals expire after 24 h. Execution is **simulated**
  (the only implemented mode; any other setting refuses to start) and labelled so everywhere. An
  action left `approved`/`executing` by a stopped instance is failed at restart.
- Every step and decision is audited (`audit_event`): ids, statuses, hashes, counts, durations —
  never payload text.

## Data handling and retention

| Data | Kept | Deleted by |
|---|---|---|
| Documents, chunks, embeddings | while the source has them | connector sync (deletions, reconcile sweeps), disconnect |
| Conversations (questions, answers, citations) | 90 days after last activity | daily purge; user delete |
| Agent runs (request text, step inputs), proposals | 90 days | daily purge |
| AI usage (tenant, user, model, token counts; no content) | 400 days | daily purge |
| Audit events (ids, statuses, counts) | 400 days | daily purge |
| Search/answer feedback | with the user | cascade on user deletion |
| Sensitive-data findings (types, counts, passage numbers; never values) | while the document exists | document deletion (listener + cascade) |
| OAuth states, processed webhooks, old sync runs | 10 min / 30 days / 90 days (latest 20 kept) | daily purge |

## Known limitations (accepted for this release)

- JWT audience isn't checked; client (`azp`) allow-lists play that role for user and admin APIs.
- OAuth `state` isn't bound to the browser session that started the flow. A state is valid only
  for the connector of the admin who started it, once, for 10 minutes, so a captured callback can
  at most complete that same flow; binding it to the session is a later hardening step.
- Rate limits fail open when Redis is down (availability over strictness); model concurrency is
  still bounded per instance.
- Live connector integrations are tested against local fakes of the provider APIs; live accounts
  are opt-in (`make test-live-connectors`).
