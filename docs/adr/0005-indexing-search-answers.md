# ADR 0005: Indexing, hybrid search and grounded answers

- **Status:** Accepted
- **Date:** 2026-11-28
- **Milestone:** M4

## Context

M4 turns stored documents into an MVP: search across sources and AI answers with citations,
without weakening M3's guarantee that nobody sees what they may not read. The planned architecture
had Python workers (parsing, embedding) behind Kafka and Spring AI for generation.

## Decisions

1. **Parsing and embedding run inside the core app** (`indexing` module): Apache Tika 3.2 for every
   format, a provider interface for embeddings. One deployable, no second queue protocol, no
   cross-process failure handling; Tika already covers HTML, PDF and Office. The Python workers stay
   planned for steps that need Python-only tooling (layout-aware PDF, OCR, local cross-encoders).
2. **Chunks carry no ACL.** Search joins each chunk to its document's live ACL. A permission change
   is effective on the next query and the two can never drift (the M1 `chunk.acl` placeholder is
   dropped).
3. **All permission-filtered reads live in `documents`** (`DocumentSearch`), resolve principals
   themselves (callers can't pass principals), filter by tenant + ACL + deleted + permission state in
   SQL, and every returned document is then late-checked (`canRead`). `answers` can't depend on
   `documents` at all.
4. **PostgreSQL for both retrievers**: full text (GIN) and pgvector (HNSW, 768 dims). No second
   search engine to keep in sync, and the permission join stays one SQL statement.
5. **Fusion by reciprocal rank**, not by mixing raw scores; a pluggable reranker (deterministic
   lexical reranker by default).
6. **Thin model clients instead of Spring AI.** Spring AI 2.1 requires Spring Framework 7.1 (Boot
   4.2; this project is on Boot 4.1), and 2.0 pulls Jackson 2 alongside Jackson 3. `EmbeddingProvider`
   and `ChatProvider` mirror Spring AI's `EmbeddingModel`/`ChatModel`, so moving later is local to
   two small packages. Providers: Ollama (default, local), OpenAI-compatible, and deterministic ones
   for tests.
7. **Grounding is enforced in code**, not only in the prompt: random-boundary source fences, the
   injection guard and output scrub, citation validation against the sources actually provided, and
   an honest insufficient-evidence reply when nothing valid remains.
8. **Old answers are re-checked**: every document shown to the model is stored with the answer;
   if any becomes unreadable, the answer is hidden.

## Alternatives considered

- Elasticsearch/OpenSearch: better text relevance out of the box, but a second store to secure and
  synchronize, and permission filtering would have to be replicated there.
- Copying ACLs onto chunks: faster filters, but every permission change becomes a mass update and a
  window where the copies are stale.
- Streaming raw model output: snappier, but it shows text before injection and citation checks; the
  stream now releases only whole, checked sentences.

## Consequences

- Retrieval quality depends on the embedding model; the deterministic test embedder only measures
  plumbing, never relevance (the evaluation report says which models produced its numbers).
- Changing the embedding dimension needs a migration (the column is `vector(768)`).
- A CPU-heavy parse runs in the app process (bounded: 2 parser threads, timeouts, size limits).
