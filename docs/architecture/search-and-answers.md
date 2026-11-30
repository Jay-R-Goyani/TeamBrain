# Search and answers (M4)

How content gets from a connector into search results and grounded AI answers, and how every
step keeps users inside what they may read. Permissions themselves: [permissions.md](permissions.md).

```
connector sync ─► document (+ ACL) ─► DocumentChanged ─► document_index (queue)
                                                              │
        indexing worker:  load ─► extract (Tika) ─► normalize ─► chunk ─► chunk rows + full-text vector
        embedding worker: chunks without a current-model vector ─► embed ─► chunk.embedding
                                                              │
user (JWT: tenant + sub) ─► principals ─► keyword (PostgreSQL FTS) ┐
                                        └► semantic (pgvector)      ├► RRF fusion ─► rerank ─► late check ─► results
                                                                    │
question ─► same retrieval ─► authorized passages ─► prompt (sources fenced as data) ─► model
         ─► injection scrub ─► citation validation ─► answer + citations ─► conversation
```

## Who owns what

| Module | Owns |
|--------|------|
| `documents` | `document`, `chunk`; **all** permission-filtered reads (`DocumentSearch`, `DocumentAccess`); the `documents::indexing` named interface (content in, chunks out) used only by `indexing` |
| `indexing` | `document_index` (pipeline state), extraction, chunking, embeddings, workers |
| `search` | query understanding, fusion, reranking, snippets, preview, search API |
| `answers` | prompts, model providers, citation validation, conversations, feedback, answer API |
| `permissions` | principals, `canRead` rules, `CurrentUsers` (who is calling, from the token) |

`answers` can't use `documents` at all (Modulith rule): it only ever sees passages `search` already
authorized. Decisions and trade-offs: [ADR 0005](../adr/0005-indexing-search-answers.md).

## 1. Indexing pipeline

**Queue.** `IndexQueue` listens to `DocumentChanged` through Spring Modulith's event registry (an
event whose listener failed, or never ran because the app stopped, is republished on restart):

| Change | Effect |
|--------|--------|
| CREATED / UPDATED | `document_index` row → `pending` with the new `target_version` |
| DELETED | chunks deleted **immediately**, row → `deleted` |
| PERMISSIONS | nothing: chunks carry no ACL, search joins the document's live ACL |

At startup the worker also queues live documents with no `document_index` row (data stored
before M4, or a lost event).

**Lifecycle** (`document_index.status`): `pending` → `processing` → `indexed` | `pending` (retry)
→ … → `failed` (after `max-attempts`, 5; backoff 30 s doubling) ; any → `deleted`.
`POST /api/v1/admin/indexing/retry` re-queues failed ones, `/reindex` re-queues a tenant.

**Claiming.** `UPDATE … WHERE … FOR UPDATE SKIP LOCKED`: several workers (or app instances) share
the queue without double work; a claim not finished within `lock-timeout` (5 min) is taken over.

**Writing chunks.** `ChunkStore.replace` locks the document row, checks it is still live **at the
version that was extracted**, deletes the old chunks and inserts the new ones in one transaction.
So there are never duplicates, leftovers of an older version, or chunks of a deleted document. If
the document changed meanwhile, the job is re-queued. If a newer version was queued while a worker
was busy, finishing the older one puts the row back to `pending` instead of `indexed`.

**Tenant.** Every chunk row carries the document's tenant, enforced by a composite foreign key.

## 2. Extraction (parsing)

`ContentExtractor`, one technology: **Apache Tika 3.2** (in-process).

| Content | How |
|---------|-----|
| text/plain, Markdown, CSV, JSON | decoded directly (charset from the content type) |
| HTML, PDF, Word, Excel, PowerPoint, RTF, ODF, ... | Tika auto-detect; its XHTML events are turned into Markdown-like text so **headings survive** (`h1` → `#`) |
| images, audio, video, fonts, archives, octet-stream | not parsed ("unsupported"); the document is indexed by title |

Safety: the stored size is checked before loading (`max-document-bytes`, 25 MB; larger → title
only); output is capped (`max-text-chars`, 2 M; marked "cut"); each parse runs on its own thread
and is abandoned after `extraction-timeout` (60 s); archives are never opened; Tika's
SecureContentHandler rejects compression bombs inside office files; parser errors become an
`ExtractionException` that carries only the exception type, never document text.
Normalization: Unicode NFC, CRLF → LF, control characters removed, runs of blank lines collapsed.

## 3. Chunking

`Chunker`: structure first, then size.

1. **Sections** at Markdown headings; each chunk keeps its heading path ("Travel > Hotels").
2. **Packing**: paragraphs are packed up to `chunk-target-chars` (1,200); a longer paragraph is split
   at sentence ends; a sentence over `chunk-max-chars` (2,000) at a word boundary.
3. **Overlap**: each chunk after the first in a section starts with the previous chunk's last
   sentence(s), up to `chunk-overlap-chars` (200).
4. **No confetti**: sections under `chunk-min-chars` (300) merge with the next one; a tiny last
   piece joins the previous chunk.
5. **Stable ids**: `chunk_key = sha256(document id | version | ordinal | text)`; the same input
   always gives the same chunks.

Why ~1,200 characters: about 300 tokens, enough for a policy paragraph with its context; small
enough that 8 passages fit comfortably in a prompt (12,000-character budget).

## 4. Embeddings

`EmbeddingProvider` (model name, dimensions, `embed(texts)`), selected by
`teambrain.embeddings.provider`:

| Provider | Model | Use |
|----------|-------|-----|
| `ollama` (default) | `nomic-embed-text`, 768 dims, local | development and self-hosting |
| `openai` | any OpenAI-compatible `/v1/embeddings` (API key from the environment) | hosted models |
| `hashing` | `hashing-bow-v1`: feature-hashed words | **tests only**: word overlap, not meaning |
| `none` | – | keyword search only |

- Embedding is a **separate step** after chunks are stored: keyword search works immediately and
  during a model outage; re-embedding after a model change is "chunks whose `embedding_model`
  isn't the current one".
- Startup check: provider dimensions must equal the `chunk.embedding` column (768); otherwise
  embeddings are disabled (logged) and search runs keyword-only.
- Each vector is stored with its model name; vectors of different models are never compared.
- **Contextual header**: what gets embedded is "document title > heading path", a blank line,
  then the chunk text. A chunk alone often doesn't say what it's about ("26 weeks for the primary
  caregiver"); with the header it's found by questions about the document. On the evaluation set
  this raised semantic MRR from 0.944 to 0.983 and hybrid Recall@5 from 0.967 to 1.0 (live models).
  The header is part of the chunk key, so renaming a document re-embeds its chunks.
- Batches of 16, 20 requests/s client-side limit, retries of connection errors / 429 / 5xx with
  backoff (Retry-After honoured), per-call timeout. Failures leave chunks pending; the next round
  retries. Deleted documents' chunks are gone, so they're never embedded.
- nomic-embed-text task prefixes ("search_document: ", "search_query: ") are configurable.

## 5. Search

### Keyword

PostgreSQL full text: `chunk.search_tsv = title (weight A) + heading (B) + text`, English
configuration, GIN index. The query is "any of the words" (`websearch_to_tsquery` with `or`),
ranked by `ts_rank_cd` (cover density: more words, closer together), so a natural question doesn't
need every word to match. Quoted phrases and `-exclusions` keep strict web-search semantics.
Configured synonyms expand the keyword side only ("pto" → leave, "paid time off", vacation).

### Vector

pgvector HNSW index (cosine). Two steps per query: the tenant's nearest ~400 chunks from the
index, then the ACL and filters; if that leaves fewer than wanted (users who can read little), an
exact search over only the readable chunks. Hits under `semantic-min-score` (0.5 for
nomic-embed-text) are ignored: vector search always returns *something*.

### Permission-aware retrieval

Every retrieval query (keyword, vector, passages, previews, suggestions, facets) lives in
`DocumentSearch`, resolves the caller's principals itself and contains the same predicate:

```sql
c.tenant_id = :t AND d.tenant_id = :t AND d.deleted_at IS NULL AND d.permission_state = 'complete'
AND d.acl ?| :principals   -- plus filters
```

Unauthorized chunks are never fetched, so they can't leak through snippets, counts, facets or
prompts. Then every document on a result page passes `canRead` (the M3 late check: freshness,
source re-verification). Denied documents are skipped and the page fills from the next candidates.

### Understanding the question

- **Instruction words aren't topics.** "Summarize", "tell", "explain", "list", "latest", ... are left
  out of the keyword query (unless nothing else is left), so "Summarize the latest team updates"
  searches for *team updates*, not for pages that happen to say "summary".
- **Recency is an intent.** "latest", "recent", "newest", "today", "this week", "last week" boost newer
  documents: up to 1.5x, halving every 30 days of age. It breaks near-ties; it doesn't override a much
  better match.
- **Typos, as a fallback.** When the words as typed find almost nothing by keyword (fewer than 3
  passages), each word that occurs in none of the company's documents is also searched as the
  closest one that does: two swapped letters first ("levae" -> "leave"), then up to one edit for
  4-letter words and two for longer ones, ties to the more common word (V13 `search_word`, updated as
  documents are indexed). Only as a fallback, because a real word the documents don't use ("stole")
  would otherwise be "corrected" into a common one ("store"); and only for keywords, since
  meaning-based search handles paraphrases itself. Corrections are never shown, and everything found
  still passes the reader's permission checks, so the vocabulary can't reveal a restricted word.
- **Teams.** A question naming "the <name> team" adds graph evidence for the projects and services
  that team owns or its people work on (see knowledge-graph.md).

### Hybrid fusion and ranking

1. Keyword and semantic retrieval run **in parallel**, 50 chunks each.
2. **Reciprocal rank fusion**: score = Σ weight / (60 + rank) over the rankings a chunk appears in.
   Ranks, not raw scores, because text rank and cosine similarity aren't on comparable scales.
3. **Group by document**: the best chunk represents it; a second matching chunk adds a little (long
   documents don't win on volume).
4. **Rerank** the top 30 (`teambrain.search.reranker`): `lexical` (deterministic) blends the fused
   score with title coverage (a title says what a document is *about*; a body can merely mention
   something), heading coverage and passage coverage. `none` keeps fusion order. A cross-encoder or
   hosted reranker implements the same `Reranker` interface.
5. **Late check**, then snippet (`ts_headline`, returned as text segments with match flags: never
   HTML), metadata, pagination (`hasMore`, no total count).

Filters: source, document type, updated after/before, author. Each is a SQL condition inside the
permission-filtered query, and the filter options (`/search/filters`) list only values present in
documents the user can read. Suggestions are titles of readable documents.

## 6. Answers

`AnswerService.ask`:

1. **Retrieve**: the same hybrid retrieval, at chunk level: up to 8 passages, at most 2 per
   document, all late-checked, cut to a 12,000-character budget. A short follow-up ("and for
   hotels?") is searched together with the previous question.
2. **Nothing found**: an honest "couldn't find enough information" reply; no model call.
3. **Prompt** (`PromptBuilder`): rules only in the system message; sources in the user message,
   each between delimiters carrying a **random per-request boundary**; anything delimiter-like is
   stripped from source text (a document can't close its block or forge a source);
   instruction-looking sentences are marked as quoted text to ignore. Earlier *questions* of the
   conversation are included, earlier *answers* never are.
4. **Model** (`ChatProvider`): `ollama` (default, local), `openai` (OpenAI-compatible), or
   `extractive`: **no model**, quotes the best-matching sentences with citations (tests, evaluation
   baseline, fallback). Temperature 0, timeout 120 s.
5. **Output checks**: answer sentences that are, or restate, an injected instruction are removed
   (`InjectionGuard.scrub`); then `CitationValidator` drops repeated sentences and citation markers
   that don't match a provided source, and checks each citation against its passage: a passage
   that shares too few words with the sentence citing it is dropped, and if none of a sentence's
   citations hold, the citation moves to a provided passage that clearly supports it (word overlap,
   no model call; the approach measured in Amazon's CiteFix study). An answer with no valid
   citation left, or the model's `INSUFFICIENT_EVIDENCE` marker, becomes the insufficient-evidence
   reply. The prompt also tells the model to use only sources that answer the question.
6. **Citations** renumbered 1..n in order of use; each carries document id, passage, title, URL,
   source, section and a snippet of the cited passage.
7. Stored in the user's conversation; the answer is returned (or streamed).

Model outage: status `ERROR`, stored, search unaffected.

### Citations

A citation can only point at one of the passages retrieved and authorized *for that answer*: the
model never sees document ids, only S1..Sn. Clicking one opens the passage through the preview
endpoint, which re-checks access. **Re-reading a conversation re-checks every cited document**: if
any is no longer readable, that answer is hidden entirely (its text may repeat what the document
said) and its citations aren't returned; `GET …/citations/{n}` returns 404 for it.


### Prompt budget, model limits, usage (release hardening)

- The whole prompt (rules, sources with titles and sections, TeamBrain's notes, earlier questions,
  the question) must fit `teambrain.answers.max-prompt-chars` (24,000): the lowest-ranked passages
  are dropped until it does. Earlier questions are cut to 400 characters each, notes to 3,000.
- The model is told its window and output cap: Ollama `num_ctx` (`context-tokens`, 8,192) and
  `num_predict` (`max-output-tokens`, 1,024); OpenAI-compatible `max_tokens`. Without `num_ctx`
  Ollama silently truncates long prompts.
- At most `max-concurrent-generations` (4) model calls per instance; others wait up to 20 s, then
  get HTTP 429 "busy" (`teambrain.answers.busy`).
- Token usage per call (as reported by Ollama `prompt_eval_count`/`eval_count` or OpenAI `usage`,
  otherwise estimated at four characters a token and marked so) goes to `ai_usage` and
  `teambrain.ai.tokens`; workspace admins see it in Admin → Overview (`GET /api/v1/workspace/usage`).
- TeamBrain's own notes (ranked people, graph facts, which repeat names and titles from documents)
  are fenced like sources and neutralised; source titles and sections are neutralised too.
- Evidence for answers follows the reranked document order of search (it used raw fusion order),
  ownership questions also get the project's graph facts, and a short follow-up is searched as
  "follow-up + earlier question" (follow-up first; a follow-up to a people question is one too).

### Answer checks (after generation)

- Citations must be backed by their passage (word overlap), otherwise they move to a passage that
  backs the sentence or go.
- **Figures must be in the cited passages.** A cited sentence with a number its sources don't contain
  ("50% of tenants" where the source says 5%) is dropped: the citation would vouch for it. Calendar
  years and list numbering are ignored, and number words count ("two" = 2).
- **Every factual sentence needs a source** (release hardening, 2026-11-30). A sentence whose
  citations none of the passages support is removed, not kept uncited. An uncited sentence gets the
  citation of a passage that clearly supports it (half its content words), or is removed. Kept
  uncited: statements of what the sources don't say ("The sources don't mention a release date"),
  questions back to the user, short lead-ins ("Here is what I found:") and TeamBrain's injection
  note; figures in them must still appear in the evidence. Counted as
  `teambrain.answers.unsupported_claims`. The streamed draft holds back uncited claims too, so they
  don't flash up before validation removes them.
- Repeated sentences, citation markers written after the full stop or on a line of their own
  (attached to the sentence above), an uncited closing "Overall, ..." sentence, and blank gaps left
  by removed sentences are tidied.
- People questions show at most 3 expert cards, only with good or strong evidence.

Measured on the evaluation set (2 live runs each): correctness 30/30 before and after; citation
precision 0.919 -> 1.0; groundedness 0.834 -> 0.84-0.86; retrieval unchanged (hybrid MRR 0.983).
### Conversations and feedback

Every query filters by tenant **and** owner: another user (or tenant) gets 404, never a 403 that
would confirm existence. Retention: conversations untouched for 90 days are deleted (nightly).
Feedback: helpful / not helpful + an optional reason code + an optional 500-character comment;
search feedback stores a SHA-256 of the query, not the query.

### Streaming

`POST /api/v1/answers/stream` (Server-Sent Events): `stage` (retrieving, generating), `delta` (raw
model text as it arrives), then `answer` (the validated answer: this replaces the draft) or `error`.
The draft is the model's unvalidated output over the same authorized sources, shown as a draft;
citations and the final text only come from the validated `answer` event.

## 7. Observability

| Metric | Tags |
|--------|------|
| `teambrain.search` (timer), `teambrain.search.results` (summary) | mode |
| `teambrain.search.feedback` | rating |
| `teambrain.embeddings` (timer) | kind (document/query), outcome |
| `teambrain.indexing.documents` | outcome (indexed / retry / failed) |
| `teambrain.indexing.duration` (timer), `teambrain.indexing.queue_lag_seconds` (gauge) | |
| `teambrain.indexing.chunks_embedded`, `teambrain.indexing.embedding_failures` | |
| `teambrain.answers` (timer) | status |
| `teambrain.answers.errors` | model |
| `teambrain.answers.invalid_citations`, `teambrain.answers.injection_scrubbed`, `teambrain.answers.feedback` | |
| M3 permission metrics | see permissions.md |

Logs carry ids, counts and exception types, never prompts, document text, tokens or queries.
`GET /api/v1/admin/indexing/status?tenant=` shows counts per state, chunks, embedded chunks,
model, queue lag and recent failures.

## Configuration

`teambrain.indexing.*`, `teambrain.embeddings.*`, `teambrain.search.*`, `teambrain.answers.*` in
`application.yaml`; environment overrides: `TEAMBRAIN_EMBEDDINGS_PROVIDER/MODEL/URL/API_KEY`,
`TEAMBRAIN_LLM_PROVIDER/MODEL/URL/API_KEY`, `TEAMBRAIN_INDEXING_WORKER`.
