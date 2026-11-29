# ADR 0007: Agents as bounded tool runs; actions executed only after hash-bound human approval

- **Status:** Accepted
- **Date:** 2026-11-29
- **Milestone:** M6

## Context

M6 adds agents (multi-step knowledge tasks) and approved actions (an agent may propose creating a
Jira issue or drafting a Slack message) on top of M3 permissions, M4 search and the M5 answer
pipeline and knowledge graph. The risks are the usual ones for agents over enterprise content:
unbounded execution, tools that widen what a user can see, and prompt injection from documents
turning into actions.

## Decisions

1. **Agents are a module (`agents`) that composes existing services, not a framework.** Tools are
   small classes implementing one interface; the registry is the only entry point; there are no
   generic database, shell, code or network tools. `agents` may depend on `search`, `graph`,
   `answers`, `permissions`, `identity`, `audit`, `shared`, `platform` and, like `answers`, **not on
   `documents`**: it only sees what the permission-aware services return (enforced by Modulith).
2. **Tool selection is deterministic.** `Planner` maps the request to an intent and a fixed list of
   tool calls; later calls take ids from earlier outputs, never document text. The model writes the
   final answer and nothing else. This closes the "a document told the agent to…" path and makes
   runs testable. A model-driven planner can be added later behind the same `Plan` contract, still
   limited to the registry and the input schemas.
3. **The answer pipeline stays the single writer of answers.** Tools produce
   `AnswerService.Gathered` (passages, notes, people); `AnswerService.ask` applies the same fences,
   injection guard, citation validation, storage and revocation rules as a plain question. For a
   plain question the agent delegates entirely, so M5 behaviour is unchanged.
4. **Hard limits in configuration:** tool calls per run, per-tool timeout, tool-phase timeout,
   concurrent runs per user, requests per minute. No planning loop exists, so no loop can run away.
   Cancellation is a flag checked between steps plus an interrupt.
5. **Actions are rows with a guarded state machine, approved by hash.** A proposal records the
   payload and its SHA-256; approval must name that hash and succeeds only through
   `UPDATE … WHERE status = 'awaiting_approval' AND payload_hash = ?`; execution claims the row the
   same way. Editing changes the hash. The requester (or a workspace admin of the same tenant)
   approves; the agent and the model have no approve path.
6. **Execution is simulated and says so.** TeamBrain's connectors are read-only by design; live
   writes would need write-scoped credentials and target-side idempotency. Rather than fake them,
   the only implemented `action-mode` is `simulated`: results carry `mode: simulated` and a note,
   the UI labels the button and the result, and any other mode setting refuses to start.
7. **Audit through the existing `audit_event`** (M3) with ids, statuses, hashes, counts and
   durations only; a workspace-scoped read for admins.
8. **Incidents join the graph** (`INCIDENT` entity, `RESOLVED` relation, incidents `AFFECT`
   projects and services and `INVOLVE` technologies and topics) with the same evidence model, so
   incident questions and the Expert Finder work from extracted facts rather than text matching.

## Alternatives considered

- **A general agent framework with model-chosen tools** (function calling). More flexible, but with
  a local 30B model and untrusted documents in context the tool choice becomes an attack surface,
  and the runs are not reproducible in tests. Deferred; the registry and schemas would be reused.
- **Executing approved actions for real through the connectors.** Requires OAuth scopes the product
  deliberately doesn't ask for and a credential model for acting as the user. Out of scope for M6.
- **A separate workflow engine or queue for runs.** Runs are short (seconds) and interactive;
  virtual threads and an SSE stream are enough. Durable background runs would need it.

## Consequences

- Requests outside the planner's patterns are plain questions; that is the safe default.
- Every proposal requires a click; there is no auto-approval, including for low-risk drafts.
- Running tasks are per instance; the database carries the cancel flag between instances.
- V14 adds `agent_task`, `agent_step`, `agent_action` and extends the graph type constraints.
