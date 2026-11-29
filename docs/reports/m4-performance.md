# M4 performance report

Measured on 2026-11-28 on one development machine: macOS, Apple Silicon, 16 CPUs, local Docker,
Ollama on the same machine. These are measurements of this setup, not capacity claims.

## Search (synthetic load test)

`make search-performance-test` (`SearchPerformanceTests`, tag `performance`, report-only in CI):
- **Data:** 20,000 documents and 40,000 chunks with 768-dimensional vectors (deterministic hashing embeddings), on Testcontainers PostgreSQL 17 + pgvector 0.8 and Redis 8.
- **Users:** a "wide" user who can read about 44% of documents, and a "narrow" user who can read about 1.4%.
- **Runs:** 100 runs per row, after warm-up.

| Operation | Before (exact vector scan) p50 / p95 | Final p50 / p95 |
|-----------|-------------------------------------|-----------------|
| Keyword retrieval, 50 chunks, wide user | 81 / 85 ms | 82 / 90 ms |
| Keyword retrieval, narrow user | 57 / 61 ms | 59 / 65 ms |
| Vector retrieval, 50 chunks, wide user | 66 / 69 ms | 89 / 96 ms |
| Vector retrieval, narrow user | 47 / 50 ms | 88 / 95 ms |
| **Hybrid search page** (both retrievers, fusion, rerank, late checks, snippets) | 181 / 234 ms | **127 / 172 ms** |
| Hybrid page with source/type filters | 181 / 238 ms | **125 / 173 ms** |

- On this synthetic set, the vector leg alone got slower with the HNSW-first query (it first fetches 400 nearest neighbours).
- The page still got faster, because the two retrievers now run in parallel.
- The final query's benefit shows up on real data, where the planner had been choosing an exact scan (next section).
- Even for the narrow user, filtered HNSW still returned 50 hits (iterative scan).

## Search on the full local corpus (real embeddings)

The core API ran on the Kayzen dataset plus the GitLab handbook:
- 6,201 documents and 61,576 chunks, all embedded with nomic-embed-text;
- each sample was a request through the HTTP API with a real Keycloak token, measured with 20 queries per user.

| | p50 | p95 |
|-|-----|-----|
| Before (planner chose an exact scan over 61k vectors) | 555 ms | 702 ms |
| After (HNSW-first CTE, exact fallback, parallel retrievers), HR user | 298 ms | 399 ms |
| After, engineering user | 298 ms | 438 ms |

Each request also includes embedding the query with Ollama (about 20–40 ms) and the `canRead` late check on every returned document.

## Answers

From the live evaluation (qwen3-coder:30b on Ollama, local):
- p50 **1.6 s**, p95 **3.6 s** end to end, including retrieval;
- time to the first streamed sentence is usually under 1 s.

With the extractive (no model) provider, p50 is 43 ms.

## Indexing

| | Result |
|-|--------|
| Text pipeline (extract, chunk, store), 6,201 documents | 61,576 chunks in 69 s (~90 docs/s) |
| Embeddings (nomic-embed-text, batch 16, ~590 characters per chunk) | ~141 chunks/s |
| New-document lag | at most one poll interval (5 s) plus processing |

## Not measured

- Concurrency beyond a single client (no load test with many users).
- Hosted model latency.
- Corpora larger than 61k chunks with real embeddings.
