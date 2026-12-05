# Monitoring, logs and metrics

## Health

| Endpoint | Where | Meaning |
|---|---|---|
| `/actuator/health/liveness` | management port 8081 (prod), 8080 locally | the JVM is running; restart if it fails |
| `/actuator/health/readiness` | same | the app can serve (database reachable); the container health check uses it |
| `/api/v1/ping` | API port, public | the API answers (no authentication, no data) |
| `/healthz` | web container | nginx is up |

Details are never shown on health endpoints. Redis is deliberately not part of health: it is an
optional cache, and its outage falls back to PostgreSQL.

## Logs

- **Format:** one JSON object per line (Elastic Common Schema) in the `prod` profile; plain text
  locally. Ship container stdout to your log store (Loki, CloudWatch, Elastic).
- **Correlation:** every request gets `requestId` (the caller's `X-Request-Id` if it is a safe
  token, otherwise a new UUID). It is echoed in the `X-Request-Id` response header, nginx forwards
  its own `$request_id`, and an unexpected 500 returns it as `errorId`, so a user's error report
  finds every log line of that request.
- **Tenant:** authenticated requests carry `tenant` (the workspace slug from the token) in the log
  context. Never the user's name, e-mail, token, question or document text.
- **What is logged:** ids, statuses, counts, durations and exception class names. Model and source
  HTTP errors log host and status only. Background jobs log tenant ids, not slugs or content.
- **Trace ids:** with tracing on (the default), every line also carries `traceId` and `spanId`, the same
  ids Admin → Requests and Tempo show.
- **Never enable** JDK HTTP wire logging (`jdk.httpclient.HttpClient.log`) in production: it
  would print Authorization headers.

## Metrics

Prometheus format at `http://core:8081/actuator/prometheus` (prod profile; not reachable through
the proxy). Every series has `application="teambrain-core"`; a counter appears once it is first used. HTTP latency histograms come from
Spring (`http_server_requests_seconds`).

| Area | Metric | Tags | Watch for |
|---|---|---|---|
| API | `http_server_requests_seconds` | uri, method, status | p95 latency, 5xx rate |
| Connectors | `teambrain_connector_sync_seconds` | type, mode, status | failed syncs, duration growth |
| | `teambrain_connector_documents_total` | type, outcome | rejected items |
| | `teambrain_connector_retries_total`, `teambrain_connector_rate_limited_total` | type | source throttling |
| | `teambrain_connector_webhooks_total` | type, outcome | rejected webhooks |
| Indexing | `teambrain_indexing_documents_total` | outcome | failures |
| | `teambrain_indexing_duration_seconds` | | slow extraction |
| | `teambrain_indexing_queue_lag_seconds` | | age of the oldest document waiting to be indexed |
| | `teambrain_indexing_chunks_embedded_total`, `teambrain_indexing_embedding_failures_total` | | embedding outages |
| Embeddings | `teambrain_embeddings_seconds` | | model latency |
| | `teambrain_embeddings_query_fallbacks_total` | | keyword-only searches (model down or slow) |
| | `teambrain_embeddings_query_cache_total` | result (hit, miss) | query-embedding cache effectiveness |
| Search | `teambrain_search_seconds` | mode | latency |
| | `teambrain_search_counts_total` | partial | "how many" answers that couldn't check every stale document |
| Answers | `teambrain_answers_seconds` | status | latency; share of `error` / `insufficient_evidence` |
| | `teambrain_answers_errors_total` | model | model failures |
| | `teambrain_answers_busy_total` | | users told to retry (raise model concurrency) |
| | `teambrain_answers_invalid_citations_total`, `..._corrected_citations_total`, `..._unsupported_figures_total`, `..._unsupported_claims_total` | | model grounding quality |
| | `teambrain_answers_injection_scrubbed_total` | | injection attempts echoed by the model |
| Model calls | `teambrain_llm_call_seconds` (histogram) | model, purpose (answer, agent, summary, planner), outcome (ok, timeout, cancelled, rejected, error class) | p95 per model, failure share |
| | `teambrain_llm_first_token_seconds` (histogram) | model, purpose | time until the first token streams back |
| AI usage | `teambrain_ai_tokens_total` | model, kind (prompt, completion) | cost |
| | `teambrain_ai_calls_total` | model, feature (answer, agent) | volume |
| Graph | `teambrain_graph_documents_total`, `teambrain_graph_duration_seconds`, `teambrain_graph_experts_seconds` | | extraction failures, Expert Finder latency |
| Agents | `teambrain_agents_tasks_total` | outcome | failed / cancelled runs |
| | `teambrain_agents_tools_total` | tool, outcome | tool failures and timeouts |
| | `teambrain_agents_model_plans_total` | outcome (planned, none, failed) | the opt-in model planner |
| Actions | `teambrain_actions_total` | event (proposed, approved, executed, rejected, failed, expired) | failures |
| | `teambrain_actions_live_total` | type, outcome (created, existing, refused, failed) | live Jira issue creation |
| Indexing | `teambrain_indexing_extractions_total` | extractor (tika, tika-ocr, text, unsupported, skipped, empty) | OCR volume, unreadable files |
| People | `teambrain_users_provisioned_total` | outcome (created, linked, refused_unverified, refused_taken) | first sign-ins |
| | `teambrain_directory_imports_total`, `teambrain_directory_people_total` | change (created, disabled) | directory imports |
| Tracing | `teambrain_traces_spans_total` | result (stored, dropped, failed) | Admin → Requests completeness |
| Permissions | `teambrain_permissions_decisions_total`, `..._stale_total`, `..._cache_total`, `..._visibility_total` | | denials, stale ACLs, cache hit rate |
| | `teambrain_permissions_source_checks_seconds`, `teambrain_permissions_principals_seconds` | | late-check and principal resolution latency |

Per-workspace AI usage (calls, prompt and completion tokens, by model, estimated or reported) is in
the database (`ai_usage`, 400 days) and shown to workspace admins: `GET /api/v1/workspace/usage?days=30`
and Admin → Overview.

### Alerts and dashboard

[`infra/observability/alerts.yml`](../../infra/observability/alerts.yml) holds 12 Prometheus rules; thresholds are
starting points. [`alerts.test.yml`](../../infra/observability/alerts.test.yml) feeds them synthetic series and checks
which fire and which stay quiet:

```sh
docker run --rm -v "$PWD/infra/observability":/cfg -w /cfg --entrypoint promtool prom/prometheus:v3.5.0 test rules alerts.test.yml
```

Percentiles need histogram buckets: `teambrain.llm.call`, `teambrain.llm.first_token`, `teambrain.search`,
`teambrain.answers` and `teambrain.permissions.source_checks` publish them (`application.yaml`), and
`DashboardMetricsTests` fails if the dashboard or an alert uses a percentile of a timer without them.

| Alert | Condition |
|---|---|
| TeamBrainDown | the metrics scrape fails for 2 minutes |
| ApiErrorRate | 5xx above 1% for 10 minutes |
| SearchSlow | p95 of `/api/v1/search` above 1 s for 15 minutes |
| LlmCallsFailing | more than 5% of model calls fail or time out for 10 minutes |
| LlmFirstTokenSlow | p95 time to first token above 10 s for 15 minutes, per model |
| UsersToldModelIsBusy | users were told to retry in the last 15 minutes |
| EmbeddingFallbacks | searches fell back to keywords |
| ConnectorSyncFailing | a sync failed in the last hour |
| IndexingStuck | the oldest waiting document waited more than 30 minutes |
| SourcePermissionChecksTimingOut | permission re-checks at sources time out |
| ActionsFailing | an approved action failed |
| TraceStoreFailing | request traces aren't being stored |

Disk (PostgreSQL, SeaweedFS volumes above 80%) belongs to the host's monitoring.

[`infra/observability/grafana/dashboards/teambrain.json`](../../infra/observability/grafana/dashboards/teambrain.json)
is the TeamBrain dashboard: overview, model calls (by model and purpose, p50/p95, time to first token, tokens,
failures, answers by status, what validation removed, agent tools), search and permissions, data, actions and
tracing, and a table of recent LLM call spans from Tempo. Latency points with a dot are exemplars: they open
the trace of that very request.

## Tracing

Every request is traced (Micrometer Tracing over OpenTelemetry, `TEAMBRAIN_TRACE_SAMPLING`, default 1.0). One
trace follows a request through its steps, across the threads it uses:

```
POST /api/v1/answers/stream                        (HTTP span: route, status)
└─ answer                                          kind, status, citations, validation results
   ├─ retrieve
   │  ├─ graph context / expert finder
   │  └─ search evidence                           mode, chunks, candidates, permission checks / denials
   │     ├─ embed query                            model, cache hit / computed / keyword fallback
   │     │  └─ model http                          host, path, status, attempts
   │     └─ permission checks                      documents, denied
   │        └─ source permission check             source, result, timeout used
   └─ llm call                                     model, purpose, sources, prompt size, prompt/output tokens,
      └─ model http stream                         first token ms, outcome; HTTP status and lines streamed
```

Agent runs add `agent run`, `plan` (intent, rules or model planner) and one `tool <name>` span per tool;
summaries add a `summary` span with one `llm call` per batch; approving an action adds `execute action`, with
`jira create issue` under it in live mode.

**No content in spans.** Tags are TeamBrain's own (`tb.*`): ids, counts, sizes, durations, outcomes and
error class names. Never a question, prompt, answer or document text, and a failure records its class name,
not its message.

### Admin → Requests (in the product)

Workspace admins see their own workspace's requests, newest first, for 7 days (`TEAMBRAIN_TRACES_RETENTION`):
route, user, duration, model calls, tokens and time to first token, with filters for "with model calls",
"failed", "slower than 5 s" and a search by request id (the `X-Request-Id` / `errorId` a user reports) or trace
id. A request opens as a waterfall of its steps, with a card per model call (model, purpose, duration, first
token, tokens/s, prompt and output tokens, sources, outcome). The same view's numbers for the last 24 hours:
requests, failures, p95, and per model calls, failures, p50/p95, first-token p95 and tokens.

The spans are kept in `trace_span` (V18), only for requests of a signed-in user of an active workspace (syncs,
indexing and anonymous calls aren't kept), at most 500 spans per request. Reading the page isn't recorded.
`TEAMBRAIN_TRACES_STORE=false` turns the store off.

### Exporting traces (Tempo, Jaeger, any OTLP backend)

Set `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT` (e.g. `http://tempo:4318/v1/traces`): the same
spans then also go there, in batches every 2 seconds. Without it nothing leaves the process.

## Local stack

```sh
make observability-up     # Prometheus :19090, Tempo (OTLP :14318), Grafana :13000
make app-run-observed     # the app with metrics on 127.0.0.1:8081 and traces to Tempo
```

Open http://localhost:13000 (TeamBrain dashboard; Explore → Tempo for traces). `make observability-down`
stops them; their data volumes survive like the rest (`make infra-reset` deletes them). A jar started by hand
takes `--spring.profiles.active=local,observability`.

For a deployment, scrape `core:8081/actuator/prometheus` from your Prometheus with `alerts.yml`, import the
dashboard, and set the OTLP endpoint above.

## Operational views in the product

- **Admin → Overview:** sources, document counts, indexing and graph backlog, model in use, AI usage.
- **Admin → Connections:** per connector status, last success, last error, sync history (runs with
  counts and errors), Sync now.
- **Admin → Requests:** every request step by step, down to each model call (see Tracing above).
- **Admin → Activity:** agent runs (last 24 h), proposals awaiting approval, limits in force, the
  audit trail (agent, action and security events).
- Platform admin API (`/api/v1/admin/indexing/status?tenant=`, `/api/v1/admin/permissions/...`)
  for cross-checking a user's access to a document.
