# M4 security review

- **Date:** 2026-11-28
- **Scope:** everything M4 added:
  - indexing, extraction and chunking;
  - search SQL, late checks, snippets, preview, suggestions and facets;
  - answers: prompt, injection, citations, conversations, feedback and streaming;
  - the employee API and its token handling;
  - the web app;
  - evaluation;
  - Kayzen/Keycloak seeding.
- **Method:** an independent read-only review (a separate agent with no access to the implementation discussion), then fixes, each backed by a regression test. M1–M3 controls: [security testing](../testing/security-testing.md) and the M3 section of the [progress tracker](../project-progress.md).

## Findings and resolution

| # | Severity | Finding | Resolution | Regression test |
|---|----------|---------|------------|-----------------|
| H1 | **High** | The chunker's heading regex had catastrophic backtracking. A document line like `# a` + thousands of spaces + `b` took minutes to process. Because it ran on the single scheduler thread, it stalled all background jobs (syncs, permission jobs, indexing) and repeated after every lock expiry. | **Fixed.** Headings are now found by a linear line scan; no regex runs on document text in the chunker. The scheduler now has a pool of 4 threads, so one stuck job no longer stops the others. | `ChunkerTests.hostileHeadingLinesAreProcessedInLinearTime` (≈ 350k hostile characters in < 2 s) |
| M1 | Medium | A job whose worker hung or died was re-claimed forever after each lock timeout and never reached `failed` (the dead letter). | **Fixed.** On re-claim, a job that has already used its last attempt is parked as `failed` with the message "abandoned". `StackOverflowError` is now handled like a parse failure. | `IndexingPipelineTests.aJobWhoseWorkerDiedOnTheLastAttemptIsParkedNotRetriedForever` |
| M2 | Medium | A Tika parse that timed out kept running, because interrupts don't stop a CPU-bound parse. It ran on an unbounded executor, so each retry could start another runaway parse. | **Mitigated.** Parsing runs on 2 dedicated threads with no queue. At most 2 runaway parses can exist; further documents fail fast ("all parsers are busy") and are retried later. A truly unstoppable parse still occupies its thread until it ends. | existing extractor tests |
| M3 | Medium | Suggestions and filter facets used only the SQL permission filter. Titles and authors of documents whose permissions were stale (older than 10 minutes) could therefore appear, even though search itself hides those documents. | **Fixed.** Every suggestion now passes `canRead`. Facets count only documents whose permissions were confirmed within the staleness window. | `SearchTests.staleUnverifiableDocumentsAreNotSuggestedOrCountedInFilters` |
| M4 | Medium | Only *cited* documents were re-checked when an old answer was displayed. An answer could paraphrase an uncited source that was later revoked. | **Fixed.** Migration V10 stores every document shown to the model with the answer. If any of them is no longer readable, the answer is hidden. The evidence ids are never sent to clients. | `AnswerServiceTests.anAnswerIsHiddenWhenAnyPassageShownToTheModelIsRevokedEvenIfUncited` |
| M5 | Medium | Streaming sent raw model output (possible injected text, invented citations, `<think>` blocks) before validation. | **Fixed.** `DraftFilter` streams only whole sentences that pass the injection checks, with markers and thinking removed. The validated answer still replaces the draft. | `AnswerGuardsTests.draftStreamsWholeCheckedSentencesWithoutMarkersOrThinking` |
| M6 | Medium | `.env.example` shipped a demo password, and `make seed` would set it, plus create a password-grant client, on any Keycloak, not just a local one. | **Fixed.** The example value is now empty, and seeding refuses to set demo passwords on a non-localhost Keycloak. | manual: `TEAMBRAIN_KEYCLOAK_URL=https://kc.example make seed` → refused |
| M7 | Medium | Query embedding sat on the request path with a 60 s timeout and 3 retries, so a hung model server could hold every search for minutes. | **Fixed.** Query embedding now has a 2 s deadline, after which search continues keyword-only. A failure skips the provider for 30 s (circuit breaker) and increments the metric `teambrain.embeddings.query_fallbacks`. | `SearchTests` (keyword fallback), live check below |
| L1 | Low | A stalled streamed model response could hold an answer thread indefinitely. | **Fixed.** The whole generation now has a deadline (`teambrain.answers.timeout`, 120 s) and is cancelled when it expires. | `AnswerServiceTests.modelOutagesAreReportedAndStored` |
| L2 | Low | A bare `[3]` or `[#3]` in the model's output would have rendered as a clickable citation. | **Fixed.** The validator strips them. | `AnswerGuardsTests.citationValidatorDropsInventedAndBareNumericMarkers` |
| L3 | Low | The injection heuristic could be bypassed with zero-width or fullwidth characters. | **Improved.** Text is NFKC-normalized and format characters are removed before matching. Homoglyphs, paraphrases and other languages still get through. This is a heuristic, and the main defence is unchanged: a random boundary, plus nothing unreadable ever reaching the prompt. | `AnswerGuardsTests.injectionGuardSeesThroughInvisibleAndFullwidthCharacters` |
| L4 | Low | The evaluation oracle treated distractor documents as readable for both tenants, which would have hidden a cross-tenant leak of a distractor. | **Fixed.** Distractors are now readable for northwind only. | the live and deterministic evaluation runs (cross-tenant leak = 0) |
| L5 | Low | Any token from the realm carrying a `tenant` claim was accepted, and Swagger listed the admin API. | **Fixed.** A token must now be issued to a configured user-facing client (`azp` ∈ `teambrain.auth.user-clients`). The OpenAPI docs cover only the employee API and can be switched off with `TEAMBRAIN_API_DOCS=false`. | `UserApiTests` (token from another client → 403) |
| L6 | Low | When the late check skipped a document, page 2 could repeat page 1's last result. | **Fixed.** Responses carry `nextOffset` and the web app continues from it. | `SearchTests.continuingFromNextOffsetNeverRepeatsAResultWhenTheLateCheckSkipsOne` |
| L7 | Low | Route parameters were put into API paths without encoding. | **Fixed.** Ids are now validated as UUIDs and URL-encoded. | typecheck, e2e |
| I1–I4 | Info | `generateSeed` could block; error messages shown to admins; document URLs had no scheme allowlist; the search-feedback hash was unkeyed. | **Fixed:** `nextBytes`; only `http(s)` URLs are sent to clients (server) and rendered (web); the feedback hash is now an HMAC keyed with the server secret plus the tenant. The admin-only error text was kept, since admins need it. | `SearchTests.onlyHttpLinksReachTheClient` |

The reviewer's **PASS** list (all checked and sound):
- the retrieval SQL filter on every method;
- late checks before snippets and prompts;
- 404 for both missing and forbidden documents;
- deletion propagation and chunk replacement races;
- conversation ownership and the tenant foreign keys;
- the tenant taken from the token, matched to an active user;
- prompt boundaries;
- parameterized SQL and escaped LIKE patterns;
- no HTML rendering in the web app and same-origin return URLs;
- per-user rate limits;
- logs that contain no content or keys.

## Security tests in place

| Area | Evidence |
|------|----------|
| Cross-tenant | `SearchTests` (tenant B's unique term is never returned to tenant A; tenant A's token can't read tenant B's document id), `UserApiTests` (a forged tenant claim gets 403), evaluation `cross_tenant_leaks = 0` |
| Unauthorized documents | `SearchTests` (restricted HR, Slack private channel, quarantined, deleted, stale), evaluation `unauthorized_results = 0`, Playwright "restricted HR content…" and "can't be opened by its URL" |
| Revocation | `SearchTests` (ACL change → gone immediately), `AnswerServiceTests` (cited **and uncited** revocation hides old answers, citations 404) |
| AI context | `AnswerServiceTests` (the prompt contains only readable passages), evaluation `unauthorized_context = 0` |
| Prompt injection | `AnswerServiceTests`, `AnswerGuardsTests`, evaluation `injection_followed = 0` on both the deterministic and live model runs |
| Citation integrity | `AnswerGuardsTests`, evaluation `invalid_citations = 0` |
| Architecture | `PermissionArchitectureTests` (every retrieval method takes the user first; only `documents` reads document rows; only `indexing` uses the indexing interface) |

## Known limits (accepted for the MVP)

- Prompt injection can't be fully prevented. The design limits its effect: the model only ever sees what the user may read, and the answer is validated afterwards.
- `teambrain-dev` (the password grant) is meant for local development and is enabled by default in `teambrain.auth.user-clients`. Production must set `TEAMBRAIN_USER_CLIENTS=teambrain-web`.
- Tokens are kept in `sessionStorage`, so script injection on the web origin could read them. The web app renders no HTML from the server; a strict CSP belongs with a production deployment.
- Rate limits fail open when Redis is down. This is chosen for availability and documented.
