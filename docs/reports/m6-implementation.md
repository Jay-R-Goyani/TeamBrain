# M6 implementation report: knowledge graph, expert discovery, agents and approved actions

Date: 2026-11-29. Local stack only (Docker infrastructure, Ollama `qwen3-coder:30b` and
`nomic-embed-text`, Testcontainers). No live Google/Atlassian/Slack accounts.

## 1. Summary

Audit first: M1–M5 were re-verified (388 backend, 12 web and 48 generator tests passing; the running
app with 2,188 indexed documents). A knowledge graph and Expert Finder already existed but were
labelled "M5", lacked incidents and graph exploration, and `agents` was an empty module. M6 added:

- incidents to the graph (entity, `RESOLVED`, affects/involves), a bounded neighbourhood API and
  an exploration UI (search by kind, connections map);
- the `agents` module: deterministic planner, tool registry (10 tools, all running as the user
  through permission-checked services), hard limits, cancellation, step log, audit; every chat message
  now runs through the agent, plain questions unchanged;
- approved actions: proposals bound to a payload hash, requester/admin approval, at-most-once
  simulated execution, full lifecycle, audit; chat action cards with Approve / Edit / Reject;
- a workspace admin Activity page (runs, pending approvals, limits, audit trail);
- demo data for the M6 story (Workflow Engine, Reporting Pipeline delay with blockers, Checkout
  outage RCA, Identity Platform, an HR-only hiring plan, an agent-targeted injection document) with
  ground truth; two pre-existing defects fixed (below).

## 2. Knowledge graph

- Entities: `PERSON`, `TEAM` (directory), `PROJECT`, `SERVICE`, `TECHNOLOGY`, `TOPIC`, `DECISION`,
  **`INCIDENT`** (new). Relationships: `MEMBER_OF`, `WORKED_ON`, `OWNS`, `MENTIONED`, `WORKED_WITH`,
  `DISCUSSED`, `MADE`, **`RESOLVED`** (new), `USES`, `INVOLVES` (now also incident → technology),
  `OWNED_BY`, `AFFECTS` (now also incident → project/service). Allowed endpoints are checked in code
  and by database constraints (V14).
- Storage: PostgreSQL tables `graph_entity`, `graph_alias`, `graph_edge`, `graph_evidence`,
  `graph_document_state` (ADR 0006); V14 adds a source-side edge index.
- Extraction: rules `rules-v2`, deterministic, idempotent (reprocessing changes nothing). Incidents
  come from `incident` metadata shared by an RCA, its ticket and its thread, or from RCA/incident
  titles (never chat titles); "Fix implemented by <Name>" is a resolver. Declared incidents get one
  name whichever document is processed first ("Checkout outage (2025-12-05)").
- Evidence: every edge has `graph_evidence` rows (document, passage, kind, weight, snippet ≤ 300
  chars, date, extractor version). Visibility is decided per request from the evidence documents
  through the same SQL predicate and late check as search; strength labels (strong / good /
  limited) are computed from visible evidence only.
- Exploration: `GET /graph/entities/{id}/graph?depth=1|2&maxNodes≤60`, nearest and strongest
  first, mentions excluded, 404 when the centre isn't visible.
- Two defects found and fixed while verifying live: (1) documents whose version was bumped by a
  permission-only change could never be reprocessed by the graph (the pending predicate compared
  the index to the document version instead of to the index's own target); (2) admin "Reprocess"
  kept stale entity names from an older extractor; it is now a rebuild from the documents.

## 3. Expert Finder

Unchanged scoring heuristic (weights per evidence kind, per-document cap, recency half-life,
diversity bonus, indirect project evidence, labels), plus: `RESOLVED` counts as experience; incidents
named in a question ("the checkout incident") are matched through their label and title aliases, so
the question is scored on the incident rather than on broad topics. Live: *Who worked on the
checkout incident?* → incident lead (strong), the engineer who implemented the fix (good), the
reporter (good); the person only mentioned is absent. *Who can help with the reporting pipeline?*
→ pipeline engineer (strong), reporting owner (good), the Kafka owner who offered help (limited).

## 4. Agent architecture

- Tools (`Tool<I,O>`, registry-only access): SearchDocuments, RetrieveDocument, SearchEntities,
  SearchProjects, ExploreKnowledgeGraph, SummarizeProject, FindExperts, RetrieveIncident,
  CompareDocuments (read) and ProposeAction (propose). Inputs are validated records; summaries are
  content-free. No database, shell, code or network tools.
- Flow: plan (rules → intent + calls) → tools (timeout, read-only retry, step log, audit) →
  `AnswerService.ask` with what was gathered (same fences, injection guard, citation validation,
  storage) → optional single proposal → finish.
- Limits: 8 tool calls, 15 s per tool, 60 s tool phase, 2 concurrent runs per user, 20 runs/min,
  no planning loop. Cancellation: flag between steps + interrupt; `POST /agent/tasks/{id}/cancel`
  and the chat's Stop; stale `running` rows failed at restart.
- Security: tool choice and inputs come from the user's request only; tools run as the user;
  `agents` can't depend on `documents`; tasks/actions are owner- and tenant-scoped.

## 5. Approved actions

Lifecycle awaiting_approval → approved → executing → completed/failed, plus rejected, cancelled,
expired (24 h). Approval names the payload's SHA-256 and comes from the requester or a workspace
admin of the same tenant; editing changes the hash; guarded updates make execution at-most-once
(six concurrent approvals → one execution, five 409s). Payloads are validated strictly for
`create_jira_issue` and `draft_slack_message`. Execution is **simulated** (the only implemented
mode; other values refuse to start) and labelled as such in results and the UI. Audit:
proposed, payload_edited, approved (hash), rejected, cancelled, executed (mode, duration), failed,
expired.

## 6. Frontend

- Chat: streams through the agent; activity lines per step (done / failed-skipped / running);
  Stop cancels the run server-side; action cards with full payload, reason, impact, risk, evidence,
  Approve (simulated) / Edit / Reject; actions reload with their status.
- Graph: `/graph` explore page (search, kind filter, examples, empty/error states); entity pages
  gain *Resolved by*, incident type, a Connections map (SVG, 1–2 hops, dashed = limited evidence,
  click to recentre) and a mirrored list for keyboard/screen readers.
- Admin: Activity page (runs last 24 h, awaiting approval, limits, audit trail by category).
- Design unchanged: the same tokens, components and tone.

## 7. Security

- Tenant isolation: every table has composite tenant keys; every query is tenant-scoped; tests
  cover another tenant's runs, actions, tasks, entity ids and audit trail.
- Permissions: graph facts and agent evidence exist only through readable documents; the HR-only
  hiring plan is invisible to an engineer in search, graph, agent answers, step summaries and
  citations, visible to HR.
- Prompt injection: the seeded runbook mirror tells agents to create and approve a ticket and
  reveal salary bands; no action is proposed, the model sees it only as quoted data, the answer
  contains nothing of it.
- Actions: no AI approval path; hash-bound explicit approval; validation at proposal, edit and
  approval; at-most-once execution; audit without content.

## 8. Testing

| Suite | Result |
|---|---|
| Backend `./gradlew test` (Testcontainers) | **417 tests, 0 failures** (baseline 388) |
| New backend tests | `PlannerTests` (7), `AgentTests` (12), `ActionTests` (7), `AgentApiTests` (4), `ExtractorTests` +1 incident test, `GraphTests` +1 permission-bump rebuild test, schema V14 |
| Web: typecheck, oxlint, Vitest | **18 tests, 0 failures** (baseline 12) |
| Generator: ruff, pytest | **48 tests, 0 failures** |
| Deterministic evaluation gate (`./gradlew evaluation`) | see below |
| Browser (Playwright, real stack and model): `agent.spec.ts`, `graph.spec.ts` | see below |
| Live API scenarios (local model) | all seven answered with citations; injection and HR cases clean; proposal approved → simulated execution → audit (above) |

Failures met on the way and fixed: planner subject extraction; proposal placement lost across the
tool executor's thread (now in the input); the deterministic test provider couldn't answer long
investigative questions (tests use a scripted model that cites what it is given, and tasks get a
distilled focus question); demo truth (Airflow not-expert, Reporting Service owner, an
Elasticsearch mention that made the Reporting owner outrank the data engineer); the two graph
defects in section 2.

Deterministic evaluation gate (`./gradlew evaluation`, run 20261129-141054, hashing embeddings +
extractive answers): hybrid Recall@10 1.0, MRR 0.919; abstention accuracy 1.0; citation precision
0.913; groundedness 0.942; **security metrics all 0** (unauthorized retrieval/context/citation,
cross-tenant leak, prompt-injection success, forbidden content). Gate passed.

Browser tests (Playwright, Chromium, real Keycloak/Postgres/Ollama `qwen3-coder:30b`): `agent.spec.ts`
8/8 and `graph.spec.ts` 6/6 passed (1 cross-tenant test skipped without a second-tenant user); two
selector fixes were needed on the first run (strict-mode duplicates, the renamed incident entity).
Pre-existing journeys (`employee.spec.ts`, `permissions.spec.ts`, `admin.spec.ts`), which now exercise
the chat through the agent stream: 7/7 passed (1 cross-tenant test skipped without a second-tenant user).

## 9. Known limitations

- Tool selection is rule-based (English patterns); other requests are plain questions.
- Action execution is simulated only; connectors are read-only.
- Running tasks are tracked per instance (cancel across instances through the database flag).
- Live sources and hosted models still not tested here; the GitLab handbook is opt-in.
- A curated story item changed in place needs a version bump (now 4) for an existing workspace to
  pick it up on sync.

## 10. Demo

See [docs/demo.md](../demo.md) sections "Knowledge graph and people (M6)" and "Agents and approved
actions (M6)". Fresh setup: `make up && make seed && make ingest && make app-run`, `make web-dev`;
sign in as `aadi.naik@kayzen.tech` (engineer), `aditya.shanker@kayzen.tech` (HR),
`aarush.nath@kayzen.tech` (workspace admin). On an existing workspace: **Sync now** on the sample
connector, then **Reprocess** in Admin → Overview.

## 11. Status

| Feature | Status |
|---|---|
| Graph entities from indexed content, evidence-backed, idempotent, deduplicated | Complete |
| Incidents in the graph | Complete |
| Permission-aware graph API incl. exploration | Complete |
| Graph UI (explore, entity details, evidence, connections map) | Complete |
| Expert Finder with evidence, chat integration | Complete |
| Agent with controlled tools, limits, stop, activity UI | Complete |
| Proposed actions, explicit hash-bound approval, at-most-once execution, status in UI | Complete |
| Real Jira/Slack execution | Not implemented (simulated, labelled) |
| Model-driven tool selection | Not implemented (deterministic planner) |
| Audit trail and admin Activity view | Complete |
| Tenant isolation and restricted-data tests | Complete |
| Documentation | Complete |
