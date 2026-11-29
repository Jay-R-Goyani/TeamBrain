# Quality pass: test, fix, retest (2026-11-28)

What was tested, what broke, what changed. Local stack only (Docker infrastructure, Ollama,
Testcontainers); no external accounts. A disposable second tenant, Globex (30 users, 195
documents), was created with the Kayzen generator and the normal seed and ingest code to test
isolation between two companies on the running system.

## Defects found and fixed

| # | Sev | Defect | Root cause | Fix | Regression test |
|---|-----|--------|------------|-----|-----------------|
| 1 | P1 | `POST /admin/indexing/reindex` reported N queued but rebuilt nothing | it reused the event path, which skips documents already indexed at their version; also one query per document in the request | one tenant-scoped statement that re-queues indexed and failed documents | `IndexingPipelineTests.reindexQueuesDocumentsAlreadyIndexedAtTheirCurrentVersion`; live: Globex 195 re-indexed in ~5 s |
| 2 | P2 | Indexing status for one tenant reported every tenant's chunk counts and queue lag (cross-tenant numbers in an admin view) | queries without a tenant filter | filtered by tenant; the global gauge keeps the global number | `IndexingPipelineTests.statusCountsOnlyTheRequestedTenantsChunks` |
| 3 | P2 | One chunk the embedding provider rejects (non-retryable) blocked all later chunks from ever being embedded | oldest-first batches; a failing batch ended every round | on a rejected batch, embed one by one and set refused chunks aside (V11 `embedding_rejected_by`); outages still just retry | `EmbeddingRejectionTests` |
| 4 | P2 | Every edit, and every reindex, threw away and recomputed all of a document's embeddings | chunk keys included the version | key = document + position + heading + text; unchanged chunks keep their vectors | `IndexingPipelineTests.anEditKeepsTheVectorsOfChunksThatDidNotChange`; live: 2nd reindex kept 204/204 vectors |
| 5 | P2 | With the database down, every request hung ≥ 20 s (Hikari's 30 s default); health hung too | default pool timeout | `connection-timeout: 5000` | live: 500 in 5.2 s with error id, health 503 in 5 s, automatic recovery |
| 6 | P2 | Answers: a model failure mid-stream (Ollama/OpenAI `error` line) produced a silently truncated answer | stream lines with `error` were ignored | treated as a failure | `ModelHttpTests` |
| 7 | P2 | Closing the browser tab kept the model generating up to 120 s; leaving the Ask page kept streaming and later navigated back | no disconnect handling server-side; no abort client-side | `SseEmitter` timeout/error cancel the generation; the page aborts on unmount | manual (server log), frontend unit test for aborts |
| 8 | P2 | A stream ending without a final event left "Writing an answer…" forever | client waited for an event that never came | the client reports an error when the stream ends early | `client.test.ts` |
| 9 | P2 | Answer API errors weren't RFC 9457, and any `IllegalArgumentException` message reached the client | local handlers returning maps | dedicated `InvalidQuestion`, problem details | `UserApiTests`, `AnswerServiceTests.questionsAreValidated` |
| 10 | P2 | Search said `mode: hybrid` while the embedding model was down (results were keyword-only) | mode came from configuration, not from what ran | reported per request | `KeywordFallbackTests` (new: the M4 report cited fallback tests that didn't exist) |
| 11 | P2 | Live model looped (same sentences 3×) and padded answers with source update dates; citation precision 0.83 | local model repetition; dates in source headers invited it | repeated sentences dropped; prompt rule on dates and repeats | `AnswerGuardsTests.repeatedSentencesAreDroppedButListsAndShortItemsKept`; live eval below |
| 12 | P2 | The password-grant dev client was accepted by default | default `user-clients` included `teambrain-dev` | default `teambrain-web`; `.env` adds the dev client locally | `UserApiTests` (other client → 403) |
| 13 | P2 | Search-feedback hashes used a public key when `TEAMBRAIN_SECRETS_KEY` was unset | fallback to empty secret | refuse to start without the key | startup check |
| 14 | P2 | Answer-feedback OpenAPI schema showed the search-feedback body | two Java records named `Feedback` | renamed; web request types now come from the contract | CI drift check, typecheck |
| 15 | P3 | A failed question left an empty conversation in the sidebar | conversation created before answering | created with the first answer | `AnswerServiceTests.questionsAreValidated` |
| 16 | P3 | Sign-in/out failures (Keycloak down) were silent or stuck on "Signing you out…" | unhandled promise rejections | messages, local sign-out fallback | manual |
| 17 | P3 | Next page briefly showed the previous page's results under "Page 2" | `keepPreviousData` with no indication | list dimmed and `aria-busy` while loading | Playwright pagination test |
| 18 | P3 | "Previous" used browser history (broken from shared links); "/" shortcut registered twice; invalid `passage` reached the API; 401 showed "something went wrong"; failed delete/feedback silent | — | URL trail of page offsets; one owner of the shortcut; validated; "Sign in again"; inline errors | Playwright pagination test |
| 19 | P3 | Rate-limit key could be left without expiry; executors never shut down; `offset` error said "page must be…"; unused code and dependencies | — | `SET NX EX` then `INCR`; `@PreDestroy`; message; removed | — |
| 20 | P3 | Docs: stale README/overview (Redis "unused", Spring AI, "planned" web/evals), wrong `gen:api` command, missing `?tenant=`, missing M4 variables in `.env.example`, migration table order | — | corrected | link check |

## Measured before → after

| Measure | Before | After |
|---------|--------|-------|
| Backend tests | 324 pass | 332 pass (8 new) |
| Browser E2E | 3 | 5 (pagination + no console errors; second tenant) — 5/5 pass |
| Web unit tests | 4 | 6 |
| Live eval citation precision / groundedness | 0.829 / 0.743 | 1.0 / 0.857 and 1.0 / 0.846 (two runs) |
| Live eval correctness | 30/30 | 30/30 and 29/30 (second run declined the prompt-injection question: safe, model variance) |
| Security metrics (deterministic + 3 live runs) | 0 | 0 |
| DB outage: request / health | hang ≥ 20 s / hang | 500 in 5.2 s / 503 in 5 s |
| Reindex (Globex, 195 docs) | no-op | re-indexed in ~5 s; second run keeps all vectors |

## Verified without changes

- **Live cross-tenant (Kayzen ↔ Globex, real tokens).** Documents, search, suggestions, filter facets, conversations, citations, answer and search feedback, continuing or deleting another tenant's conversation, and the admin API were all checked: everything is 404, 403 or empty. Asking Globex about Kayzen salaries gives an insufficient-evidence reply with no Kayzen citations.
- **Dependency outages.** With Redis, Kafka or Keycloak down (existing tokens), search kept working and an engineer still couldn't see or open the HR document. The system recovered after each restart.
- **Model outages.** With the embedding model down or hung, search falls back to keywords at the 2 s deadline and then skips the model for 30 s, so later searches take 0.12 s. Answers return "unavailable" immediately when the model server is down, and at the deadline when it hangs.
- **Flakiness.** One earlier full run had 151 failures: S3 404s and Slack sync assertions. Four later full runs were clean, and the failure wasn't reproduced. Cause unknown.

## Not tested / limits

- Live Google, Atlassian and Slack accounts; hosted (OpenAI-compatible) models.
- Load with many concurrent users.
- Performance comparisons: this machine's load average was 19–27 on 16 CPUs during the final run. Even unchanged SQL paths were slower than in the earlier run (keyword p50 82 → 102 ms), so no performance change can be claimed in either direction.
- Python workers don't exist (ADR 0005).
