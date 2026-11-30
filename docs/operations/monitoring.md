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
| Answers | `teambrain_answers_seconds` | status | latency; share of `error` / `insufficient_evidence` |
| | `teambrain_answers_errors_total` | model | model failures |
| | `teambrain_answers_busy_total` | | users told to retry (raise model concurrency) |
| | `teambrain_answers_invalid_citations_total`, `..._corrected_citations_total`, `..._unsupported_figures_total`, `..._unsupported_claims_total` | | model grounding quality |
| | `teambrain_answers_injection_scrubbed_total` | | injection attempts echoed by the model |
| AI usage | `teambrain_ai_tokens_total` | model, kind (prompt, completion) | cost |
| | `teambrain_ai_calls_total` | model, feature (answer, agent) | volume |
| Graph | `teambrain_graph_documents_total`, `teambrain_graph_duration_seconds`, `teambrain_graph_experts_seconds` | | extraction failures, Expert Finder latency |
| Agents | `teambrain_agents_tasks_total` | outcome | failed / cancelled runs |
| | `teambrain_agents_tools_total` | tool, outcome | tool failures and timeouts |
| Actions | `teambrain_actions_total` | event (proposed, approved, executed, rejected, failed, expired) | failures |
| Permissions | `teambrain_permissions_decisions_total`, `..._stale_total`, `..._cache_total`, `..._visibility_total` | | denials, stale ACLs, cache hit rate |
| | `teambrain_permissions_source_checks_seconds`, `teambrain_permissions_principals_seconds` | | late-check and principal resolution latency |

Per-workspace AI usage (calls, prompt and completion tokens, by model, estimated or reported) is in
the database (`ai_usage`, 400 days) and shown to workspace admins: `GET /api/v1/workspace/usage?days=30`
and Admin → Overview.

### Suggested alerts

| Alert | Condition |
|---|---|
| API errors | 5xx rate above 1% for 10 minutes |
| API latency | p95 of non-streaming `/api/v1/search` above 1 s for 15 minutes |
| Sync failing | a connector's last successful sync older than 3× its interval (Admin → Connections also shows it) |
| Indexing stuck | `document_index` rows `failed` growing, or `pending` not shrinking for 30 minutes |
| Model down | `teambrain_answers_errors_total` or `teambrain_embeddings_query_fallbacks_total` rising |
| Users waiting | `teambrain_answers_busy_total` above 0 for 15 minutes |
| Actions failing | `teambrain_actions_total{event="failed"}` above 0 |
| Disk | PostgreSQL or SeaweedFS volume above 80% |

## Operational views in the product

- **Admin → Overview:** sources, document counts, indexing and graph backlog, model in use, AI usage.
- **Admin → Connections:** per connector status, last success, last error, sync history (runs with
  counts and errors), Sync now.
- **Admin → Activity:** agent runs (last 24 h), proposals awaiting approval, limits in force, the
  audit trail (agent, action and security events).
- Platform admin API (`/api/v1/admin/indexing/status?tenant=`, `/api/v1/admin/permissions/...`)
  for cross-checking a user's access to a document.
