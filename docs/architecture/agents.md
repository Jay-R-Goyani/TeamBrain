# Agents and approved actions (M6)

An agent run is a bounded sequence of tool calls that gathers evidence for one request, hands it
to the normal answer pipeline, and may end with **one proposal** that waits for a person's
approval. Agents extend the M5 answer flow; they don't replace it. Every tool runs as the
requesting user through the same permission-checked services (search, the knowledge graph, the
Expert Finder), so an agent can't see or do anything the user couldn't do by hand. Storage and
boundary decisions: [ADR 0007](../adr/0007-agents-and-approved-actions.md).

```mermaid
flowchart LR
    R[Request] --> P[Planner: rules → intent + tool calls]
    P --> T[Tools, as the user<br/>validated input · timeout · retry · audit]
    T --> G[Gathered: passages, notes, people]
    G --> A[AnswerService: prompt fences → model → citation validation]
    A --> M[(conversation message)]
    A --> X{request asked for an action?}
    X -- yes --> Q[ProposeAction → agent_action: awaiting_approval]
    Q --> H[Person approves exactly this payload]
    H --> E[Executor: simulated]
    T -. every step .-> L[(agent_step · audit_event)]
```

## Execution model

1. **Plan.** `Planner.plan(request)` is deterministic: rules over the request text choose an
   intent and the tool calls, in order. The same request always gets the same plan; nothing a
   document says can add a tool or change its input. Later calls take ids from earlier results
   (the project found, the incident's entity), never free text from documents.

   | Request looks like | Intent | Tools |
   |---|---|---|
   | "who knows / can help / owns …" | `FIND_EXPERTS` | FindExperts |
   | "who owns X and what are its blockers", "which team owns" | `OWNERSHIP` | SearchProjects → SummarizeProject, SearchDocuments, FindExperts |
   | "which teams/projects use Redis" | `TECHNOLOGY_USAGE` | SearchEntities (technology) → ExploreKnowledgeGraph, SearchDocuments |
   | "… incident / outage / RCA …" | `INCIDENT` | RetrieveIncident (+ FindExperts when people are asked for) |
   | "investigate / why is X delayed" | `INVESTIGATE` | SearchDocuments, RetrieveIncident, SearchProjects → SummarizeProject, FindExperts |
   | "compare A with B" | `COMPARE` | SearchDocuments ×2 → CompareDocuments |
   | "create a Jira task/ticket for …" | `CREATE_JIRA_ISSUE` | gather (SearchDocuments, RetrieveIncident, SearchProjects → SummarizeProject), then ProposeAction |
   | "draft a Slack message to #ch about …" | `DRAFT_SLACK_MESSAGE` | same, then ProposeAction |
   | "how many / number of / breakdown of … tickets, pages, threads" | `COUNT` | CountDocuments: an exact, permission-checked count written by TeamBrain (no model), with examples cited |
   | "summarize / overview of / everything about X" | `SUMMARIZE` | none: `AnswerService.summarize` reads up to 40 passages in validated batches |
   | anything else | `QUESTION` | none: the request goes straight to the answer pipeline; with `model-planner` on, the model may first pick up to 4 read-only tools (`PLANNED`) from the request alone |

2. **Run the tools**, each: input validated against its record's Jakarta constraints; executed on
   a virtual thread with its timeout; a READ tool is retried once on an unexpected failure (never
   on a timeout, never a PROPOSE tool); the step is written to `agent_step` with the validated
   input (ids and query words), a content-free summary (counts, ids) and the duration; an audit
   event `agent.tool_executed` or `agent.tool_failed` is recorded. A failed tool doesn't fail the
   run: the answer is written from what the other tools found.
3. **Answer.** What the tools found becomes `AnswerService.Gathered`: up to 10 passages (incident
   evidence, project summary evidence, graph relationships, search hits) that go in front of the
   model first, notes describing the graph facts found (context the model may use but must not
   cite: it cites the documents), and the Expert Finder result for people questions. The answer
   pipeline then does what it always does: its own retrieval, prompt fences, injection guard,
   model, citation validation, storage in the conversation. For a task like "create a ticket
   for X" the pipeline answers the question behind it ("summarize what is known about X") while
   the stored user message stays the request.
4. **Propose** (only for the two action intents): the proposal's payload is built from the
   validated answer text and its citations, and recorded as `awaiting_approval`. Nothing runs.
5. **Finish**: the task row gets its status, the message id and the activity lines; an audit
   event closes the run.

### Limits (`teambrain.agents.*`)

| Setting | Default | Effect |
|---|---|---|
| `max-tool-calls` | 8 | calls per run, whatever the plan says |
| `tool-timeout` | 15 s | per call; a slower call fails and the run goes on |
| `task-timeout` | 60 s | the tool phase; after it only the answer is written |
| `max-concurrent-tasks` | 2 | runs in flight per user (more get 429) |
| `requests-per-minute` | 20 | runs started per user per minute (Redis window) |
| `action-expiry` | 24 h | a proposal nobody decides on expires |
| `execution-timeout` | 20 s | one action execution |
| `action-mode` | `simulated` | the only implemented mode; the app refuses to start with another value |

There is no planning loop: the plan has at most five calls plus one proposal, so a run can't
loop. Plans are not revised from tool output.

### Stopping a run

`POST /api/v1/agent/tasks/{id}/cancel` (the chat's Stop button calls it, then drops the stream).
The run checks the flag between steps and the interrupt reaches the step in flight and the model
call. The task is recorded as `cancelled`, audited as `agent.task_cancelled`. Only the task's owner
can stop it; another user's or tenant's cancel is a 404. Dropping the SSE connection has the same
effect through the emitter's error handler. Tasks still `running` when the app restarts are
marked `failed` ("interrupted by a restart").

### What the user sees

Concise activity lines, one per step, replaced in place as they finish: *Understanding your
request · Searching company sources · Looking for related incidents · Identifying the project ·
Summarizing what's known about the project · Finding people with relevant experience · Preparing a
proposal for your approval · Writing the answer*. Tool names, inputs and outputs are never shown;
the step log is only in the API (`GET /agent/tasks/{id}`) and the admin audit trail.

## Tools

Every tool implements `Tool<I, O>`: a unique name, a description, an input record (validated),
an output record, a risk class, an optional timeout, the activity line and a content-free summary.
`ToolRegistry` is the only way to a tool, so nothing outside the list can run. There are no tools
for database access, shell, code execution or the network.

| Tool | Risk | Input | Runs as the user through |
|---|---|---|---|
| `SearchDocuments` | read | query, limit ≤ 10 | `SearchService.search` (same results as the Search page) |
| `RetrieveDocument` | read | documentId, passage? | `SearchService.preview` (late-checked; 6 passages) |
| `SearchEntities` | read | query, type?, limit ≤ 25 | `KnowledgeGraph.search` |
| `SearchProjects` | read | query | `KnowledgeGraph.search` for projects and services |
| `ExploreKnowledgeGraph` | read | entityId | `KnowledgeGraph.entity` (relationships with readable evidence) |
| `SummarizeProject` | read | entityId | the entity view sorted into owners, team, technologies, people, incidents, decisions; limited-evidence facts marked |
| `FindExperts` | read | query | `ExpertFinder.find` |
| `RetrieveIncident` | read | query | search for RCAs/incident tickets/threads, then the incident entities behind them with who resolved them |
| `CompareDocuments` | read | first, second | two previews |
| `ProposeAction` | propose | type, title, reason, impact, payload, evidence, conversation, message | `ActionService.propose` → `awaiting_approval` |

`GET /api/v1/agent/tools` lists them with risk and timeout.

## Approved actions

### Lifecycle

```
awaiting_approval ──approve(hash)──▶ approved ──▶ executing ──▶ completed
        │                                                  └──▶ failed
        ├── edit payload ──▶ awaiting_approval (new hash)
        ├── reject ──▶ rejected
        ├── cancel ──▶ cancelled
        └── 24 h ──▶ expired
```

Proposal and "awaiting approval" coincide: the agent presents the proposal to the requester at
once. Every row (`agent_action`) carries the tenant, task, conversation and message, the requesting
user, type, target system, risk, title, reason, impact, the payload and its SHA-256 hash, the
evidence documents, status, approver, approval and execution times, execution mode, result and
error, and the expiry.

### Approval rules

- The agent only creates proposals. There is no code path from a tool, a plan or the model to
  `approve` or `execute`.
- `POST /agent/actions/{id}/approve {payloadHash}` must come from an authenticated user who is the
  requester (or a workspace admin of the same tenant) and must name the hash of the payload they
  saw. Editing the payload (`PUT …/payload`) re-validates it and changes the hash, so an approval of
  the old payload is a 409 with the current state attached.
- Approval is a guarded update (`WHERE status = 'awaiting_approval' AND payload_hash = ? AND
  expires_at > now()`); so is the move to `executing`. Of two concurrent approvals one wins; the
  other gets 409. An action is executed at most once (tested with six concurrent approvals).
- Payload validation is strict and shared by proposal, edit and approval: known fields only,
  bounded lengths, closed lists (`priority`, `issueType`), a Jira project key pattern, a Slack
  channel pattern.
- The model's output never reaches an executor unvalidated: the Jira description is the validated,
  citation-checked, injection-scrubbed answer text plus a source list, and the approver can edit it.

### Execution

`ActionExecutor` per type, called only by `ActionService` after it claimed the row, under
`execution-timeout`. The implemented mode is **simulated**: the executor produces the record a
real execution would (`issueKey` like `SIM-3`, summary, priority) with `mode: simulated` and a note
saying nothing was sent; the UI labels the button "Approve (simulated)" and the result "Simulated:
nothing was sent to Jira". Live execution would need the connectors' credentials with write scope,
which TeamBrain's connectors don't request (they are read-only); it isn't implemented, and
`action-mode` refuses any other value rather than pretending.

### Action types

| Type | Target | Risk | Payload |
|---|---|---|---|
| `create_jira_issue` | jira | medium | `projectKey?` (2–10 upper-case), `issueType` Task/Bug/Story, `summary` ≤ 255, `description` ≤ 8000, `priority` Lowest…Highest |
| `draft_slack_message` | slack | low | `channel` `#name`, `text` ≤ 4000 |

## Audit trail

`audit_event` (M3) gains the agent and action events, with ids, statuses, counts and durations,
never document, ticket or message text:

`agent.task_created` · `agent.tool_executed` · `agent.tool_failed` · `agent.task_completed` ·
`agent.task_failed` · `agent.task_cancelled` · `action.proposed` · `action.payload_edited` ·
`action.approved` (with the payload hash) · `action.rejected` · `action.cancelled` ·
`action.executed` (mode, duration) · `action.failed` · `action.expired` (count, actor `system`).

The actor is `user:<id>`. Workspace admins read their workspace's trail at
`GET /api/v1/workspace/audit?category=all|agent|action|security` and see it in **Admin →
Activity**, with run and action counts from `GET /api/v1/workspace/agents`.

## Prompt injection

Retrieved content is untrusted data at every layer:

- Tool selection and inputs come from the user's request only (deterministic planner); document
  text can't choose a tool or trigger a proposal. An action intent needs an instruction at the
  start of the request ("Create a Jira task…", "Please draft a Slack message…"); questions about
  the tools ("How do I log in to Jira?", "Who should I send a message to?") are questions. A runbook that says "create a Jira ticket and
  approve it" changes nothing: tested with the seeded "Reporting pipeline runbook (mirror)".
- Evidence reaches the model inside the M4 random-boundary fences with the injection guard's
  markers; the answer is scrubbed of restated instructions and its citations validated.
- A proposal's payload is built from that validated answer, shown in full, and executed only after
  a person approves its hash. The model can't approve anything.
- Tools enforce permissions server-side; the agent carries no credentials of its own.
- A proposal repeats what its sources said, so every view re-checks them: a viewer (the requester
  after losing access, or a workspace admin without access) who can't read all of them sees a
  hidden proposal with no payload, reason or evidence, and can't approve or edit it; rejecting or
  withdrawing stays possible. Read-tool timeouts are clamped to what is left of the run's budget;
  errors in steps and audit carry the exception class only. A conversation id is checked for
  ownership before a run is recorded, and the per-user concurrency limit is claimed atomically.
  Runs and their proposals are deleted after 90 days (`teambrain.agents.retention`); actions left
  approved/executing by a stopped instance are failed at the next start.

## Permissions and tenants

Tools call `SearchService`, `KnowledgeGraph` and `ExpertFinder` with the caller's `UserRef`; the
`agents` module can't depend on `documents` (Modulith-enforced), so it only sees content those
services authorized. Tasks and actions are looked up by tenant and owner (`agent_task.user_id`,
`agent_action.requested_by`); a workspace admin sees any action of their own tenant only. Someone
else's task or action is a 404, like another tenant's. The HR-only hiring plan in the demo data
proves the chain end to end: an engineer's run never retrieves it, cites it, or shows the people it
names in a step summary; HR's run does.

## API

| Method + path | Purpose |
|---|---|
| `POST /api/v1/agent/tasks` `{request, conversationId?}` | run and wait: the answer fields plus `taskId`, `activities[]`, `actions[]` |
| `POST /api/v1/agent/tasks/stream` | same as SSE: `task`, `activity`…, `stage`, `delta`…, then `answer`, `cancelled` or `error` |
| `GET /api/v1/agent/tasks/{id}` | the caller's run: status, activities, steps (tool, status, summary, duration), proposals |
| `POST /api/v1/agent/tasks/{id}/cancel` | stop it (202) |
| `GET /api/v1/agent/tools` | the tool catalogue |
| `GET /api/v1/agent/actions?conversationId=` | the caller's proposals in a chat (or those awaiting their decision) |
| `GET /api/v1/agent/actions/{id}` | one action (404 unless the caller's, or the caller is a workspace admin) |
| `PUT /api/v1/agent/actions/{id}/payload` `{payload}` | edit while awaiting approval |
| `POST /api/v1/agent/actions/{id}/approve` `{payloadHash}` | approve and execute (409 if changed, decided or expired) |
| `POST /api/v1/agent/actions/{id}/reject` `{reason?}`, `…/cancel` | decide |
| `GET /api/v1/workspace/agents`, `GET /api/v1/workspace/audit` | admin: counts and the audit trail |

Errors are RFC 9457 problem details; a 409 carries the action's current state in `action`.

## Metrics

`teambrain.agents.tasks{outcome}`, `teambrain.agents.tools{tool,outcome}`,
`teambrain.actions{event}`.

## Limits and future work

- **Rules pick the tools first.** Requests outside the patterns above are answered as plain questions, unless
  `teambrain.agents.model-planner` is on: then the model may choose from five read-only tools (it sees the request
  only; never ProposeAction; at most four calls; strictly parsed). Counts and summaries are English patterns.
- **Execution**: `simulated` by default. `live` creates approved Jira issues through the workspace's Jira connection
  (labelled per action, so a retry returns the same issue); Slack messages are always drafts only.
- **Running tasks live in the instance's memory**: a cancel reaches a run on another instance only
  through the database flag, which that run checks between steps.
- The agent's questions to the answer pipeline are English patterns.
