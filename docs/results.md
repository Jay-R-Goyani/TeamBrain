# Measured results

What has been measured, how, and what hasn't. Everything here ran on one development machine
(macOS, Apple Silicon, 16 CPUs, local Docker, Ollama on the same machine) unless stated otherwise.
These are measurements of that setup, not capacity claims.

## Permissions: can a user ever see a document they shouldn't?

The rule the whole system is built around. Three independent ways of checking it:

| Check | How | Result |
|-------|-----|--------|
| Property-based leak suite (jqwik) | 115 random "worlds" (~60 with group cycles), ~335 random permission changes, ~19,200 user × document checks; fixed seed plus a new random seed every CI run | **0 leaks, 0 wrong denials** |
| Independent oracle | A separately written permission model compared with the real read path on the generated company: 200 users × 2,000 objects (400,000 pairs) + 10,000 sampled late checks | **0 mismatches** |
| Mutation testing | 12 permission bugs injected into production code (drop the tenant filter, skip nested groups, keep disabled users, ignore deletions, prefix-match ACLs, accept another user's cache entry, …) | **12/12 caught** (the leak suite alone caught 11; the forged cache entry needed a targeted test) |

Revocation latency (20 runs each, fake source APIs): Drive share removed → incremental sync p95
9–13 ms; Slack private-channel member removed → sync p95 63–144 ms; user disabled p95 4–6 ms.
End to end, a revocation at the source is bounded by the connector's polling interval (≤ ~3 min
for Drive/Slack) or caught earlier by the late check, which re-asks the source for stale documents.

Effective principals for a user (2,000 users / 400 groups / 3 sources / 20,000 documents):
cached p95 0.48–0.69 ms, uncached p95 2.5–5.0 ms.

How the suites work: [security testing](testing/security-testing.md). Design:
[permissions](architecture/permissions.md).

## Search latency and throughput

| Scenario | p50 | p95 |
|----------|-----|-----|
| Hybrid search page, 20,000 docs / 40,000 chunks (synthetic), incl. fusion, rerank, late checks, snippets | 127 ms | 172 ms |
| Same, keyword leg alone | 82 ms | 90 ms |
| Real API over HTTP with a Keycloak token, 6,201 docs / 61,576 chunks embedded with nomic-embed-text | 298 ms | 399–438 ms |

- The real-corpus number was 555 / 702 ms before switching the vector query to an HNSW-first CTE
  with an exact fallback and running the two retrievers in parallel.
- A load test found search capped at 20 req/s (p50 1.2 s at 25 users): query embeddings shared a
  synchronized, sleeping throttle with background indexing. After the fix: **315 req/s, p50 77 ms**
  at 25 concurrent users.
- Indexing: ~90 documents/s extraction and chunking; ~141 chunks/s embedding with local Ollama.

## Retrieval and answer quality

Dev-set numbers (the set the system was developed against) and the method are in
[evaluation](architecture/evaluation.md). Treat dev-set scores as regression checks, not as quality
claims: the questions were written alongside the system.

**Held-out, real data.** 72 questions written from the public GitLab handbook (4,206 pages, 59,463
chunks), never used for tuning; local models (nomic-embed-text, qwen3-coder:30b). 60 answerable:

| Retrieval | Recall@10 | MRR |
|-----------|-----------|-----|
| Keyword (PostgreSQL full-text) | 0.54 | 0.37 |
| Semantic (pgvector) | 0.95 | 0.91 |
| Hybrid (RRF + lexical rerank) | 0.95 | 0.74 |

Answers: 42 / 60 correct (checked by hand as well as by the scorer), 8 false abstentions, 11 / 12
unanswerable questions refused, citation precision 0.61 (a lower bound: unlabelled relevant pages
count as wrong). Against the dev set, hybrid MRR drops from 0.98 to 0.74 and correctness from 1.0
to 0.70. The main causes: keyword ranking that doesn't down-weight common words drags hybrid below
semantic alone; long pages whose answering paragraph isn't among the passages given to the model; no
notion of time for undated pages. The held-out run also exposed a query-plan bug that made keyword
search take seconds on a large index (fixed: p50 5,267 → 122 ms). Details and ten worked failures:
[evaluation](architecture/evaluation.md#held-out-evaluation-on-real-data-gitlab-handbook-heldout-v1).
No permission metrics here: every handbook page is public, so the dev set and the demo company stay
the security gate.

## Security reviews

Each milestone ended with a read-only review by a reviewer that hadn't seen the implementation
discussion, followed by fixes, each with a regression test.

| Review | Found | Outcome |
|--------|-------|---------|
| Permissions (M3) | 3 High, 6 Medium, 6 Low, 4 Info. E.g. a Slack channel made private kept old threads visible to the whole workspace; Drive vouched for files whose inherited sharing may have changed | All High/Medium fixed except one Medium documented as a bounded limitation (late check re-reads the ACL, not group memberships) |
| Search and answers (M4) | 1 High (catastrophic regex backtracking in the chunker stalled all background jobs), 7 Medium (e.g. streaming sent unvalidated model output before citation checks; a hung embedding server could hold every search for minutes), 7 Low, 4 Info | All High/Medium fixed; one Low (injection heuristic bypassable by homoglyphs/paraphrase) remains a heuristic |
| Release readiness (M1–M6) | 1 P0 (removing and re-adding a connector lost documents for good), 11 P1 (action payload leak, SSRF, unbounded prompts, retry loops, dev defaults accepted in deployments, …) | All P0/P1 fixed |

## Tests

As of the last full run (2026-12-05): 524 backend tests (JUnit, Testcontainers PostgreSQL/Redis/Kafka,
fake source APIs), web unit tests (Vitest), 24/24 Playwright journeys against the real local stack
(Keycloak sign-in, search, ask, citations, HR-only content hidden from engineering, second tenant,
agent approval flow), and the deterministic evaluation gate. Module boundaries are enforced by
Spring Modulith tests that are themselves tested against deliberately broken fixtures.

## Verified against real accounts

| Source | Status |
|--------|--------|
| Slack | **Verified** with a real (free-plan) workspace: 30 channels, 251 threads of demo content. It found a bug the fakes couldn't: the app synced nothing while showing "Connected", because the bot was in no channel. Fixed: the connector joins public channels itself and reports "Reconnect needed" with the reason when it can't. |
| Google Drive, Confluence, Jira | Not yet verified against live accounts. The connectors run against fakes built from the published API specs; `make test-live-connectors` is ready for real credentials ([setup](connectors/README.md)). |
| Hosted models (OpenAI-compatible) | Not tested. Local models through Ollama are. |

## Not measured

- Multi-instance behaviour (cache invalidation across instances, cross-instance cancellation).
- Latency of Confluence/Jira late checks against real Atlassian.
- Anything at real-company scale; the largest corpus indexed is 6,201 documents.
