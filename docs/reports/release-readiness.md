# TeamBrain release readiness report (M1–M6)

Date: 2026-11-30. Scope: the existing M1–M6 product; no new features. Environment: Apple M4 Max
(16 cores, 128 GB), Docker Desktop (16 CPUs, 32 GB), local Ollama (`qwen3-coder:30b`,
`nomic-embed-text`), Keycloak 26.8, PostgreSQL 17 + pgvector 0.8.7. A corporate TLS-inspecting
proxy (Netskope) sits on this machine's network; it affected image builds only (see I).

## A. Executive summary

TeamBrain works end to end on the local stack and on a reproducible, TLS-terminated staging
deployment built from the repository alone. The audit found **one P0** (data loss on connector
reconnect), **eleven P1s** (an action-payload leak, SSRF, ungrounded sentences reaching users, unbounded
prompts, unrequested action proposals, sync loops, credential retry storms, unbounded async work,
retention gaps, dev defaults accepted in deployments) and many P2/P3s. All P0/P1 items are fixed and
covered by tests, as are almost all P2s. One performance bottleneck found by measurement (search
capped at 20 req/s) is fixed: 315 req/s at p50 77 ms.

Every gate below is met for staging. Production needs decisions only a person can take: live
connector accounts, a hosted or GPU model endpoint, real domains and secrets, and acceptance of the
documented limitations (simulated actions, rule-based planner).

**Recommendation: Ready for staging** (details in M).

## B. M1–M6 verification matrix

Status legend: **Verified** = implemented and verified by automated tests and/or the live stack;
**Verified (fakes)** = real integration code verified against local fakes of the provider API;
**Simulated** = deliberately not real, labelled in the product; **Blocked** = needs external
accounts.

| Milestone | Feature | Status | Evidence | Fixed in this pass | Remaining limitations |
|---|---|---|---|---|---|
| M1 | Repo, build (`-Werror`), modular monolith (Modulith boundaries) | Verified | `./gradlew build` 458 tests; `ModularityTests` | admin may read `answers` (usage) | — |
| M1 | Docker infra (dev), health checks, persistence | Verified | `make up`, staging rehearsal, restart/recreate | deploy stack added | single-node Kafka/Keycloak/SeaweedFS |
| M1 | Keycloak auth, tenant model | Verified | `UserApiTests`, e2e sign-in/out | suspended tenant locked out; admin API client check | no JWT audience check (azp allow-lists instead) |
| M1 | Kayzen generator (deterministic), connector SPI, handbook connector | Verified | 48 pytest, `HandbookConnectorTests`, `KayzenConnectorTests` | malformed items skipped, not fatal | — |
| M1 | Migrations from fresh and existing DB | Verified | staging: 16 applied on empty DB; dev: V15–V16 applied to populated DB; `SchemaMigrationTests` | V15, V16 | forward-only (documented) |
| M2 | Google Drive, Confluence, Jira, Slack connectors | Verified (fakes) | connector suites (137 tests with admin) | SSRF, redirects, size caps, poison items, reconcile backoff, reauth for all, reconnect revival | **Blocked:** live accounts not available here (`make test-live-connectors` is opt-in); Atlassian OAuth 3LO untested |
| M2 | OAuth flow, refresh, revocation | Verified (fakes) | Drive OAuth tests | refresh serialized across instances in one transaction | state not bound to browser session |
| M2 | User/group sync, incremental, deletions, freshness, history | Verified (fakes) | `SyncEngineTests`, `DeletionLatencyTests`, `SyncReliabilityTests` | stuck runs recovered, global sync limit, purge | Slack messages older than 30 days not re-swept for deletion |
| M2 | Disconnect / reconnect | Verified | new tests (Kayzen, Slack) | **P0** tombstone revival | — |
| M3 | Identity mapping, ACLs, group expansion, permission-aware retrieval/citations/previews/AI context | Verified | `PermissionLeakPropertyTests` (≥10,000 checks), truth oracle, revocation tests, eval security = 0 | action payloads re-checked | rate limits fail open without Redis |
| M4 | Parsing, chunking, embeddings, keyword/vector/hybrid, rerank, filters, pagination | Verified | indexing/search suites; eval hybrid Recall@10 1.0, MRR 0.936 | answer evidence follows reranked order; query embeddings unthrottled + cached | — |
| M4 | Idempotent indexing, reprocessing, error recovery | Verified | `IndexingPipelineTests`, version guard tests | `enqueueMissing` catches lagging versions; event resubmission | — |
| M5 | RAG, citations, streaming, history, follow-ups, feedback | Verified | answer suites; e2e employee journey; live Kayzen eval | unsupported claims removed; prompt budget; `num_ctx`/`num_predict`; follow-up retrieval | correctness metric is substring-based |
| M5 | Insufficient / conflicting evidence | Verified | abstention 1.0; Kayzen `unknown_fact` (Atlas release date → insufficient) | outdated technology labelled with date | conflict detection is prompt + dates, not a classifier |
| M6 | Graph extraction, normalisation, dedup, evidence, exploration, rebuild, permissions | Verified | graph suites; Kayzen eval: uses precision 0.917 / recall 1.0 | `rules-v3` (replaced tech), graph worker lock | rules-based extraction (conventions) |
| M6 | Expert Finder, scoring, evidence | Verified | Kayzen eval: expert top-1 7/7, MRR 1.0, service owner 4/4, owner first 7/8 | owners first for ownership questions | CRM owner listed only as "Product" |
| M6 | Agent tools, limits, cancellation, errors | Verified | agent suites; e2e stop; planner intent 21/21 | imperative-only actions, timeout clamp, atomic limit | rule-based planner (English patterns) |
| M6 | Approvals, idempotent execution, audit | Verified | `ActionTests` (concurrency, hash, expiry, redaction), e2e approve/reject | redaction, stuck-action recovery | **Simulated** execution (no Jira/Slack writes) |
| M6 | Prompt-injection defences | Verified | eval injection = 0; Kayzen injection 4/4; e2e | notes/titles neutralised and fenced | — |
| Ops | Observability, deployment, backup/restore | Verified | staging smoke 12/12; restore rehearsal | all new | no bundled dashboards (alert rules documented) |

## C. Issues found

Severity per the brief. "Test" = automated test added or updated; "Live" = verified on the running stack.

| # | Sev | Issue | Root cause | Fix | Verified |
|---|---|---|---|---|---|
| 1 | P0 | Removing and re-adding a connector (or a false reconcile/late-check deletion) lost documents for good | unknown-version deletions bumped the stored version; the same version written again was "stale" forever | `deleted_unversioned` tombstones revive on the next write (V16, legacy backfill) | Test (6 + connector reconnect tests) |
| 2 | P1 | Proposed-action payloads (drawn from documents) readable by workspace admins and after revocation | views didn't re-check the sources | every view re-checks evidence; unreadable → hidden, no approve/edit | Test |
| 3 | P1 | SSRF: Atlassian `siteUrl` prefix check (`http://localhost.evil.com`), redirects followed with credentials | weak validation, `Redirect.NORMAL` | exact-host allow-list, same-host manual redirects | Test |
| 4 | P1 | Uncited or unsupported sentences shown as answers (e.g. an invented release date) | validator only stripped markers | claims need a supporting passage or are removed; draft stream holds them back | Test; evals improved |
| 5 | P1 | No context/output cap to the model; prompt size unbounded by notes/history | not configured | `num_ctx`, `num_predict`/`max_tokens`, whole-prompt budget | Test, live |
| 6 | P1 | Graph notes (document-derived names, titles) entered the prompt unfenced | notes treated as trusted | fenced + neutralised; flagged for scrubbing | Test |
| 7 | P1 | "How do I log in to Jira?" proposed a Jira issue | action regex matched anywhere | instruction must start the request | Test, Kayzen planner 21/21 |
| 8 | P1 | Failing reconcile retried every minute and starved incremental syncs | no backoff on failures | exponential backoff, fall-through, reset after 3 | Test |
| 9 | P1 | Revoked API tokens retried every few minutes (non-OAuth) | reauth state ignored | skip and clear on new secrets/success | Test |
| 10 | P1 | Unbounded async listeners could exhaust the DB pool; failed events waited for restart | unlimited executor | concurrency limit 8, resubmission every 5 min, completed events deleted | Test |
| 11 | P1 | Deployments could start with the published dev key, `change-me` passwords, the password-grant client | no startup checks | `ProductionGuard` (all non-local profiles) | Test, live (refused) |
| 12 | P1 | Agent requests, step inputs, proposals, audit kept forever | no retention | 90 d runs, 400 d audit/usage purges | Test (schema), code |
| 13 | P2 | Search throughput capped at 20 req/s (p50 1.2 s at 25 users) | query embeddings shared a synchronized, sleeping indexing throttle | queries bounded by concurrency, cached; throttle sleeps outside the lock | Live load test (315 req/s) |
| 14 | P2 | Suspended workspace's users still used the API; scheduler still synced it | status never checked | `CurrentUsers` and scheduler check tenant status | Test |
| 15 | P2 | Platform admin API accepted the role from any realm client | role-only check | role + `azp` in admin clients | Test |
| 16 | P2 | Webhook bodies unbounded; JSON responses up to 2 GB; Drive file size from tenant config | missing caps | 1 MB / 32 MB / clamp | Test |
| 17 | P2 | Owners ranked below prolific contributors ("Who owns Project Atlas?") | ownership not distinguished | primary owner roles first | Kayzen owner-first 3/8 → 7/8 |
| 18 | P2 | Deterministic answerer failed long investigative questions | command words diluted coverage, no stemming | ignore command words, light stemming | Evals: answered 20 → 22, correct 18 → 19 |
| 19 | P2 | Sync rows stuck "running" after a crash; manual/webhook syncs bypassed the limit; drain loops pinned scheduler threads; graph worker unclaimed | missing recovery/limits | startup housekeeping, one sync limit, per-tick caps, pool 8, advisory lock | Test |
| 20 | P2 | OAuth refresh race could lose Atlassian's rotated refresh token | per-JVM lock, writes in separate statements | DB lock + one transaction, re-read inside | Test (existing refresh suites) |
| 21 | P2 | Actions left approved/executing by a stopped instance hung | no recovery | failed with "interrupted" at start | Code + test suites |
| 22 | P2 | Incidents limited before visibility (hidden ones crowded out visible) | order of operations | visibility first | Test suites |
| 23 | P2 | Web: no error boundary, history capped at 30, silent rename/delete failures, session expiry abrupt, stuck skeletons, screen-reader flooding, touch menus hidden, sync freshness | various | fixed (39 unit tests, e2e) | Test, e2e 23/23 |
| 24 | P2 | Web container died if the API wasn't resolvable at start; stale IP after API replacement | nginx static upstream | per-request DNS resolution | Live (core recreated, API 200) |
| 25 | P3 | Quadratic regex on long chat lines (3 s on 50k chars) | backtracking | linear equivalent | Measured |
| 26 | P3 | Secrets in script argv, errors with provider messages in audit | — | class names only in audit/steps | Code |
| 27 | P3 | No request ids, unstructured logs, metrics not exposed | — | request/tenant MDC, ECS JSON, Prometheus on 8081 | Live |
| — | info | Spelling vocabulary as an existence oracle | — | verified not observable (corrections never returned) | Analysis |

## D. Security results

| Area | Result |
|---|---|
| Tenant isolation | Composite tenant keys and tenant-scoped queries everywhere; other tenant = 404. Leak property suite ≥10,000 checks, 0 leaks; eval `cross_tenant_leak` 0; e2e cross-tenant 2/2 |
| Permission enforcement | Early SQL filter + late check on every surface; revocation hides old answers and now proposals; Kayzen restricted cases 8/8 (HR salary bands, Falcon hiring plan, leadership Nimbus) |
| Authentication | PKCE, short tokens, silent renew; azp allow-list; disabled user and suspended workspace locked out immediately; admin API needs admin client |
| Authorization | Role + ownership checks server-side; workspace admin bound to own tenant; admin can't approve what they can't read |
| Prompt injection | eval `prompt_injection_success` 0; Kayzen injection 4/4 (no action, no salary bands, clean payload); notes fenced |
| Agent security | Fixed tool registry, no DB/shell/network tools; actions only from explicit instructions; timeouts clamped |
| Action security | Hash-bound approval, at-most-once execution (6 concurrent approvals → 1), expiry, redaction, simulated execution labelled |
| Secret handling | AES-GCM with AAD, key rotation, write-only API; gitleaks over full history: 0 findings (fixtures allow-listed); prod guard refuses dev secrets (verified live); logs carry no tokens or content |
| Dependencies | `npm audit --omit=dev`: 0 vulnerabilities |

## E. Test results (final run, 2026-11-30)

| Suite | Tests | Passed | Failed | Skipped | Notes |
|---|---|---|---|---|---|
| Backend `./gradlew build` (unit + integration, Testcontainers) | 458 | 458 | 0 | 0 | baseline 417 |
| Evaluation gate: search/answers (deterministic) | 39 questions | gate passed | 0 security failures | — | Recall@10 1.0, MRR 0.936, answered 22/30, correct 19/30, citation precision 0.92, groundedness 0.945, abstention 1.0 |
| Evaluation gate: Kayzen product (deterministic) | 71 cases | 66 (every gated category at or above its floor) | 5 not gated: CRM owner first, 4 technology-usage answers (extractive limit) | — | 0 security failures |
| Kayzen product evaluation, live model (`qwen3-coder:30b`) | 71 cases | 70 | 1 (CRM owner first) | — | all categories incl. technology-usage answers 4/4 |
| Web: typecheck, oxlint, Vitest, build | 39 | 39 | 0 | 0 | baseline 18 |
| Kayzen generator: ruff, pytest | 48 | 48 | 0 | 0 | |
| Browser e2e, dev stack (Playwright, live model) | 23 | 23 | 0 | 0 | incl. cross-tenant with a second company |
| Browser e2e, staging over TLS | 21 + 12 (rebuilt) | all | 0 | 2 (no second-company user in staging) | plus 6/6 after restore |
| Staging smoke | 12 | 12 | 0 | 0 | before and after restore, after recreate |
| Secrets scan (gitleaks, history) | — | 0 findings | — | — | |

## F. Performance (measured; dev stack, one core instance, local models)

Load tool: [`evals/load/load_test.py`](../../evals/load/load_test.py), 30 demo users, fixed request
counts; 429s are per-user limits working as designed.

| Scenario | Concurrency | Requests | Errors | req/s | p50 | p95 | p99 |
|---|---|---|---|---|---|---|---|
| `/me` (token validation + identity) | 25 | 2,000 | 0 | 2,273 | 9 ms | 22 ms | 30 ms |
| Search (before fix) | 25 | 1,500 | 0 | 18.7 | 1,245 ms | 1,260 ms | 2,335 ms |
| Search (after fix) | 1 | 200 | 0 | 41.7 | 24 ms | 27 ms | 30 ms |
| Search (after fix) | 25 | 1,500 | 0 | 315 | 77 ms | 99 ms | 115 ms |
| Search, every query new (no cache) | 25 | 1,500 | 0 | 231 | 87 ms | 174 ms | 185 ms |
| Typeahead | 10 | 500 | 0 | 1,376 | 6 ms | 13 ms | 14 ms |
| Graph entity search | 10 | 500 | 0 | 1,447 | 6 ms | 12 ms | 18 ms |
| Expert Finder (before → after) | 10 | 300 | 0 | 61 → 272 | 40 → 32 ms | 457 → 67 ms | 859 → 89 ms |
| Conversation list | 10 | 500 | 0 | 3,375 | 3 ms | 4 ms | 6 ms |
| Answer, streamed (LLM) | 1 | 6 | 0 | 0.4 | 2.3 s | 3.9 s | — |
| Answer, streamed (LLM) | 4 | 12 | 0 | 0.5 | 8.0 s | 9.5 s | — |
| Agent investigation (LLM) | 1 | 3 | 0 | 0.3 | 3.7 s | 3.7 s | — |

First streamed event (progress) arrives in 5–6 ms; answer time is the model's. The app peaked at
350% CPU and 800 MB RSS under the 25-user search load. Ingestion on staging: 1,952 documents
synced in 5.9 s, parsed and chunked in 51 s (38 docs/s), all 2,082 passages embedded and the graph
extracted within minutes with local models. Bottleneck at scale is the chat model (one local GPU
serialises answers: p50 2.3 s alone, 8 s with 4 concurrent askers).

## G. Reliability

| Scenario | Result |
|---|---|
| Crash/restart during sync | runs marked failed at start (lock-aware), cursor resumes; test |
| Duplicate/concurrent syncs | per-connector lock + one global limit; test |
| Reconcile failing repeatedly | backoff, incremental continues, reset after 3; test |
| Revoked credentials | connector paused until fixed; test |
| Rate limits, provider 5xx, network | retries with backoff, Retry-After; tests |
| Malformed content | item skipped and counted; reconcile doesn't sweep it; tests |
| Kafka/outbox failures | events stored first, resubmitted every 5 min; test |
| Indexing failures | leases, retries with backoff, failed state visible; tests |
| Model down / slow | keyword-only search fallback (2 s, 30 s breaker); "unavailable" answers; 429 when saturated |
| Agent run / action interrupted | failed at start, never re-executed |
| Web started before API / API replaced | serves, reconnects per request (live) |
| Backup → damage → restore | exact row counts restored, app and sign-in work (live) |

## H. UX

Fixed: error boundary with reload, lazy-page fallbacks, 100-chat history, visible rename/delete
errors and pending delete, silent token renewal with retry on 401 and a "session expired" message,
error states for every admin/search/chat query, feedback errors, select defaults in connect forms,
sync polling with "Sync requested…" and a sync history panel, a single polite live region instead of
token-by-token announcements, touch-visible chat menus, autoscroll only near the bottom, action
card Withdraw/Reload/fresh state, focus rings, heading order, keyboard tabs, admin sign-out and skip
link, readable OAuth errors, stream inactivity timeout, AI usage on the admin overview. Checked at
375 px width: chat, graph, people, search, admin pages render without horizontal page scroll (the
admin tab strip scrolls by itself). No placeholder or no-op controls were found.

## I. Infrastructure

- **Images:** `apps/core/Dockerfile` (Gradle build image, layered JRE runtime, non-root, health check
  on 8081, 795 MB), `apps/web/Dockerfile` (nginx-unprivileged, runtime config, CSP/HSTS-ready
  headers, 84 MB). Builds accept a proxy CA as a BuildKit secret (needed here: Netskope intercepts
  GitHub, so the Gradle wrapper download failed in containers; the build now uses the Gradle image).
- **Deployment:** `infra/deploy` Compose stack (Caddy TLS, Keycloak production mode on PostgreSQL,
  memory limits, health-ordered start, graceful stop), clean start to healthy in 50 s.
- **Database:** 16 migrations, fresh and upgrade paths verified; new indexes for scanned queries;
  retention purges.
- **Workers:** scheduler pool 8, bounded per-tick work, cross-instance locks.
- **Configuration:** `prod` profile; every environment value from variables; guard against dev values.
- **Monitoring:** health/readiness, ECS JSON logs with request and tenant ids, Prometheus metrics on
  the management port, alert suggestions.
- **CI:** + image builds and web-image runtime check, gitleaks, `npm audit`, deploy-compose
  validation, the Kayzen evaluation gate.

## J. Documentation (new or updated)

New: [operations/deployment.md](../operations/deployment.md),
[operations/monitoring.md](../operations/monitoring.md),
[operations/backup-and-recovery.md](../operations/backup-and-recovery.md),
[operations/runbook.md](../operations/runbook.md), [security/security-model.md](../security/security-model.md),
[product/user-guide.md](../product/user-guide.md), this report, `evals/load/load_test.py`.
Updated: README, [ci.md](../ci.md), [api/README.md](../api/README.md) and `openapi.json`,
[architecture/search-and-answers.md](../architecture/search-and-answers.md),
[architecture/knowledge-graph.md](../architecture/knowledge-graph.md),
[architecture/agents.md](../architecture/agents.md), [architecture/connectors.md](../architecture/connectors.md),
Makefile targets (`deploy-*`, `load-test`, `evaluation-kayzen`).

## K. Remaining issues (known, documented, not blocking staging)

| Sev | Item |
|---|---|
| Blocked | Live Google/Atlassian/Slack accounts: integrations verified against fakes only; Atlassian OAuth 3LO untested |
| Limitation | Action execution is simulated (by design until write-scoped credentials exist) |
| Limitation | Tool selection is a rule-based English planner |
| P3 | No JWT audience validation (azp allow-lists used); OAuth state not bound to browser session |
| P3 | Rate limits fail open when Redis is down (model concurrency still bounded) |
| P3 | Graph: "Product: X" owner lines not treated as ownership (CRM); a few extra technology facts from mentions (Salesforce for the CRM migration, Java for the reporting pipeline) |
| P3 | Deterministic test answerer can't use graph notes (technology-usage answers judged with the live model only) |
| P3 | Web main bundle 245 KB gzipped (no vendor split) |
| P3 | Slack deletions older than 30 days aren't re-swept; Keycloak groups aren't namespaced per tenant (TeamBrain doesn't use them for access) |
| P3 | No bundled Grafana dashboards (metrics and alert rules documented) |
| P3 | Single-node Kafka, Keycloak, SeaweedFS in the Compose stack; managed services recommended for production |

## L. Release readiness scorecard

| Gate / area | Status |
|---|---|
| 1 Build (backend, web, images) | Ready |
| 2 Core functionality (M1–M6 workflows) | Ready with limitations (simulated actions, rule planner) |
| 3 Security | Ready (no open P0/P1) |
| 4 Data integrity | Ready (P0 fixed; restore exact) |
| 5 Reliability | Ready |
| 6 AI quality | Ready (grounded, cited, abstains; live Kayzen 70/71) |
| 7 UX | Ready |
| 8 Operations (monitoring, logs, health, backup, recovery) | Ready with limitations (no dashboards) |
| 9 Deployment (reproducible staging) | Ready (rehearsed with TLS on one host) |
| Connectors against real providers | Blocked (needs accounts) |
| 10 Final approval | Pending human approval |

## M. Final recommendation

**Ready for staging.** Every release gate that can be checked here is met: builds, 458 backend and 39
web tests, both evaluation gates, 23/23 browser journeys, security counters at zero, a TLS staging
stack that starts clean, passes its smoke checks, survives container replacement, and restores
from backup exactly. It is not yet "ready for production pending approval" because the connectors
have never synced a real Google/Atlassian/Slack account, which is the product's core input, and the
model endpoint for a shared environment isn't chosen. Run the staging deployment against real
sandbox accounts (`make test-live-connectors` plus a week of scheduled syncs), then decide.

## N. Demo instructions

Local (development stack):

```sh
make up                                  # Postgres, Redis, Kafka, SeaweedFS, Keycloak (healthy)
make seed && make ingest                 # 1. 2. Kayzen users/groups (Keycloak + TeamBrain), one sync; reset = run again
make app-run                             # API on :8080 (or: java -jar apps/core/build/libs/core-0.1.0-SNAPSHOT.jar)
make web-dev                             # http://localhost:5173
```

Staging-style (TLS, containers): `make deploy-build deploy-up deploy-seed deploy-smoke`, then
`https://teambrain.localhost:18443` with the rehearsal env (see deployment guide).

Password for every demo user: `TEAMBRAIN_DEMO_PASSWORD` from `.env`.

3. **Admin:** sign in as `aarush.nath@kayzen.tech` → sidebar account menu → Workspace admin.
4. **Workspace:** Overview shows sources, documents, graph and AI usage.
5. **Connectors:** Connections lists the Kayzen sample (and the handbook if added); open Sync history.
6. **Sync:** press Sync now; the row shows "Sync requested…", then the new run in the history.
7. **Employee:** sign out, sign in as `aadi.naik@kayzen.tech` (engineer).
8. **Search:** Search → "leave policy"; filters; open a result.
9. **Ask:** "What is our leave policy?", then "and for contractors?" (follow-up).
10. **Citations:** click `[1]` or a source chip; open the source document.
11. **Graph:** Explore knowledge graph → "Checkout" → Checkout outage → Show map.
12. **Experts:** "Who knows Kafka?" or People → Kafka: reasons and strength per person.
13. **Agent:** "Investigate why the reporting pipeline is delayed and identify the people who can help."
14. **Propose:** "Create a Jira task for the reporting pipeline issue." → a proposal card.
15. **Approve or reject:** Approve → Completed (simulated, labelled); or Reject/Withdraw another.
16. **Audit:** as the admin, Admin → Activity → Actions / Agent tabs.

Permission checks to show: as the engineer ask "What are the salary bands?" (nothing), then as
`aditya.shanker@kayzen.tech` (HR) the same question (answered with the HR document).
