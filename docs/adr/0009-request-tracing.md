# ADR 0009: Request tracing and Admin → Requests

- **Status:** Accepted
- **Date:** 2026-12-05
- **Milestone:** post-M6 hardening

## Context

TeamBrain had logs (with a request id), Prometheus metrics and health checks, but no way to see one request's
path: how long search, permission re-checks and each model call took, what a model call cost, why a request was
slow or failed. Operators need it in Grafana/Tempo; workspace admins, who have neither, need it in the product.

## Decisions

1. **Micrometer Tracing over the OpenTelemetry SDK** (`spring-boot-starter-opentelemetry`), every request sampled
   by default. Spring traces the HTTP request; TeamBrain adds spans for its own steps through one small helper,
   `shared.Traces` (`step(name)`, `tb.*` tags, `wrap` for work handed to another thread, `fail` with the error
   class only). Spring Security's per-filter observations are off (noise).
2. **One `llm call` span per model call**, opened on the request's thread around the provider call: model,
   purpose (answer, agent, summary, planner), sources, prompt size, reported or estimated tokens, time to first
   token, outcome (ok, timeout, cancelled, rejected, error class). The same values feed the
   `teambrain.llm.call` and `teambrain.llm.first_token` histograms. `ModelHttp` adds the HTTP attempt under it.
3. **No content in traces.** Tags carry ids, counts, sizes, durations and outcomes; never questions, prompts,
   answers or document text. Prompts aren't kept even for admins: they contain passages the admin may not be
   allowed to read.
4. **The product keeps its own copy for Admin → Requests.** A `SpanExporter` (`observability.TraceStore`) writes
   spans of identified requests to `trace_span` (V18): a trace is identified when `CurrentUsers` resolves a user,
   which ties it to that workspace and user. Background work and anonymous calls aren't kept. Only `tb.*` tags and
   the HTTP method, route, status and outcome are stored. Every read is scoped to the caller's workspace; reading
   traces excludes its own trace. Kept 7 days, at most 500 spans per request.
5. **OTLP export is opt-in** (`MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT`). The repository ships a
   local Prometheus + Tempo + Grafana stack (`make observability-up`) with the TeamBrain dashboard and 12 alert
   rules, which a deployment can reuse.

## Consequences

- Each request costs a few extra rows (about 10–30 spans); writes are batched off the request path, and a store
  failure never affects the request (`teambrain_traces_spans_total{result="failed"}` alerts on it).
- A trace id sent by a caller (`traceparent`) is honoured, but rows are keyed and read by workspace, so a reused
  id can't mix two workspaces' requests.
- The extractive provider shows as a model call too (purpose answer, model `extractive-v1 (no LLM)`), so the
  view looks the same with and without a model.
- Work handed to another thread must be wrapped (`Traces.wrap`) or its steps leave the request: tests cover the
  SSE workers, model calls, tools, permission checks and action execution.
- Also fixed here: `ai_usage` refused the `summary` and `planner` features, so their tokens weren't recorded.
