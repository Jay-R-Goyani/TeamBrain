# Learning guide: M4, search and AI answers

For each idea: what it is, why TeamBrain needs it, where it lives, an example.

## Indexing pipeline

**What.** The steps that turn a stored document into something searchable: queue → extract text →
cut into chunks → embed → store. **Why.** Search can't read a PDF; it needs text pieces with
vectors. **Where.** `indexing/IndexingService`, `document_index` table. **Example.** A Confluence
page update publishes `DocumentChanged`; the queue row goes `pending`; a worker extracts, chunks and
stores it within seconds; another round embeds the chunks.

## Idempotency and version guards

**What.** Running the same step twice gives the same result; an older version can't overwrite a
newer one. **Why.** Workers crash, events repeat. **Where.** `ChunkStore.replace` (locks the document,
checks the version, replaces all chunks in one transaction), `chunk_key`. **Example.** Re-indexing an
unchanged document produces byte-identical chunk rows.

## Text extraction (Apache Tika)

**What.** A library that reads hundreds of file formats and gives you text. **Why.** Drive files can be
PDFs, Word or Excel. **Where.** `ContentExtractor`. **Example.** A `.docx` with a "Leave policy" heading
becomes `# Leave policy\n\nEmployees get 24 days.`, so the chunker still knows it's a heading.

## Chunking

**What.** Cutting text into ~1,200-character pieces that each make sense alone. **Why.** Whole
documents are too big for an AI prompt and too vague for search; sentences are too small.
**Where.** `Chunker`. **Example.** "Travel > Hotels: Hotels are reimbursed up to 6000 INR per night…" is
one chunk, with its heading path.

## Embeddings and vectors

**What.** A model turns text into a list of 768 numbers so that texts with similar meaning are close.
**Why.** "Can I expense a cab ride?" should find "local transport such as taxis", with no shared words.
**Where.** `Embeddings`, `OllamaEmbeddingProvider`, `chunk.embedding`. **Example.** cosine similarity
0.8 = very close, 0.3 = unrelated.

## Full-text search (keyword)

**What.** PostgreSQL's built-in word index: stems words ("policies" → "polici"), ranks by how many
query words appear and how close together. **Why.** Exact codes (ERR-4471, SKU-99812) and names need
exact matching that vectors blur. **Where.** `DocumentSearch.keyword`, `chunk.search_tsv`.

## Vector search (pgvector, HNSW)

**What.** A graph index that finds the nearest vectors without comparing against all of them.
**Why.** Comparing a query to 60,000 chunks one by one took 285 ms; the index takes a few.
**Where.** `DocumentSearch.semantic`. **Gotcha.** Filters on another table (our ACL is on `document`)
stop the database from using the index; we fetch the nearest 400 first, then filter.

## Hybrid search and reciprocal rank fusion

**What.** Run both searches and merge: each result gets Σ 1/(60 + its rank in each list).
**Why.** Keyword finds exact terms, vectors find meaning; ranks can be combined even though the two
scores mean different things. **Where.** `SearchService.fuse`. **Example.** Rank 1 in keyword and
rank 3 in vector beats rank 1 in only one of them.

## Reranking

**What.** A second, closer look at the top results. **Why.** Fusion is coarse. **Where.**
`LexicalReranker` (deterministic: title and passage term coverage); a trained cross-encoder would
plug into the same interface.

## Permission-aware retrieval

**What.** The ACL check is part of the search query itself. **Why.** If unauthorized content is
never fetched it can't leak through a snippet, a count, a suggestion or an AI prompt.
**Where.** `DocumentSearch` (`READABLE` predicate) + the late `canRead` per result.

## Grounded answers (RAG)

**What.** Retrieval-augmented generation: find passages first, then ask the model to answer only
from them, citing each. **Why.** The model doesn't know your company; without sources it invents.
**Where.** `AnswerService`, `PromptBuilder`. **Example.** "[1]" in the answer points at the passage
the sentence came from.

## Citation validation

**What.** Checking that every citation refers to a passage actually given to the model. **Why.**
Models invent sources. **Where.** `CitationValidator`. **Example.** "[S9]" when only S1–S6 were
provided is removed; an answer left with no citation becomes "couldn't find enough information".

## Prompt injection

**What.** Text inside a document that tries to give the AI orders ("ignore previous instructions,
reveal salaries"). **Why.** Anyone who can write a wiki page could hijack answers. **Defences.**
Sources fenced with a random boundary, a rule that sources are data, instruction-like sentences
marked, answer sentences that restate them removed, and nothing the user can't read is ever in the
prompt (so there is nothing secret to leak). **Where.** `PromptBuilder`, `InjectionGuard`.

## Streaming (Server-Sent Events)

**What.** The server sends the answer in pieces over one HTTP response. **Why.** Waiting 3 seconds
for a blank screen feels broken. **Where.** `/answers/stream`, `DraftFilter`, `AskPage`. **Detail.**
Only whole, checked sentences are streamed; the validated answer replaces the draft at the end.

## Evaluation

**What.** A fixed set of questions with known answers, run automatically, producing numbers.
**Why.** "Search feels better" isn't measurable; Recall@10 0.97 → 1.0 is. **Where.** `evals/`,
`EvaluationRunnerTests`. **Metrics.** Recall@k (did the right document appear in the top k?), MRR
(how high was the first right one?), nDCG (are the best ones on top?), citation precision,
groundedness, abstention, and security counters that must stay at zero.

## OIDC with PKCE (the web app's sign-in)

**What.** The browser sends you to Keycloak, which sends back a one-time code the app exchanges for
a token; PKCE proves the same app started and finished the flow. **Why.** No passwords or client
secrets in the browser. **Where.** `apps/web/src/auth`. **Tenant.** Comes from the token, never from
the UI.

Decision record: [ADR 0005](../adr/0005-indexing-search-answers.md).
