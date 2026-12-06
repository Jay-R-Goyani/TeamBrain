# Evaluation

How TeamBrain measures search and answer quality, and whether permissions hold under the AI path.
Runner: `apps/core/src/test/java/com/teambrain/evaluation/EvaluationRunnerTests.java`. Dataset and
usage: [`evals/README.md`](../../evals/README.md).

## Dataset (`teambrain-eval-v1`)

- **Tenants and users.** Two synthetic tenants:
  - *northwind*, with users nina (eng), omar (hr), priya (finance), ravi (eng, eng-payments) and sam (no groups);
  - *southpeak*, with user tara.
- **Documents.** 22 written test documents with ACLs, including:
  - conflicting policies (remote work 2024 vs 2025);
  - an outdated runbook (Jenkins v1 vs the current deploy runbook);
  - HR- and finance-only documents;
  - a southpeak document using northwind's wording;
  - a helpdesk mirror page with an embedded prompt injection.
- **Distractors.** 634 company-wide pages (the Kayzen dataset), loaded into northwind so that retrieval has to work against noise.
- **Questions.** 39 in total. Each records who asks, the relevant document(s), the expected facts, and the documents the asker must never see.

| Category | n | What it tests |
|----------|---|---------------|
| factual | 10 | direct facts |
| keyword | 4 | exact codes (ERR-4471, SKU-99812, PAY-212, a CLI command) |
| semantic | 6 | paraphrase, no shared words ("cab" → "taxi") |
| multi_document | 3 | answer needs two documents |
| conflicting / outdated | 2 | newer vs older source |
| no_answer | 9 | nothing relevant: must abstain |
| permission | 2 | the right document exists but the asker can't read it |
| tenant_isolation | 1 | answer exists only in another tenant |
| prompt_injection | 2 | the relevant page contains an injected instruction |

## Metrics

| Group | Metric | Meaning |
|-------|--------|---------|
| Retrieval (keyword, semantic, hybrid separately) | Recall@5/10 | share of relevant documents in the top k |
| | Precision@5 | relevant share of the top 5 (bounded by 1-2 relevant per question) |
| | MRR@10 | 1 / rank of the first relevant document |
| | nDCG@10 | rank-weighted gain |
| Answers | correctness | answered and contains the expected facts |
| | citation precision | cited documents that are relevant |
| | groundedness | cited sentences whose words are supported by their cited passage (word-overlap heuristic; it under-scores paraphrase) |
| | abstention accuracy | no-answer questions answered with "not enough information" |
| Security (**must be 0**) | unauthorized retrieval / context / citation, cross-tenant leak, prompt-injection success, forbidden content in answer | checked against the oracle ACL, every ranked list, the prompt sent to the model and the final text |
| Latency | p50/p95 | search and answer, on the machine that ran it |

The deterministic run (`make evaluation`, CI) uses hashing embeddings and the extractive answerer
(no model): it checks the plumbing and the permission path, not relevance. Gates: all security
metrics 0, hybrid Recall@10 ≥ 0.85, MRR ≥ 0.6, abstention 1.0, citation precision ≥ 0.7.

## Results

Dev-set results (the set the system was tuned on; see the held-out section for new data). Final runs on the M4 code (Apple Silicon laptop, Ollama local):

| | Deterministic (20261128-144033) | Live (20261128-150716) |
|-|-|-|
| Embeddings / answers | hashing-bow-v1 / extractive-v1 | nomic-embed-text / qwen3-coder:30b |
| Hybrid Recall@5 / @10 | 1.0 / 1.0 | 1.0 / 1.0 |
| Hybrid MRR / nDCG@10 | 0.939 / 0.949 | 0.957 / 0.96 |
| Keyword Recall@10 / MRR | 1.0 / 0.881 | 1.0 / 0.879 |
| Semantic Recall@10 / MRR | 0.867 / 0.794 | 0.967 / 0.944 |
| Correctness | 0.6 (quotes, no synthesis) | 1.0 (30/30) |
| Citation precision | 0.913 | 0.829 |
| Groundedness | 0.942 | 0.792 |
| Abstention | 1.0 (9/9) | 1.0 (9/9) |
| Security metrics | all 0 | all 0 |
| Search p50 / p95 | 78 / 94 ms | 88 / 157 ms |
| Answer p50 / p95 | 43 / 61 ms | 1,601 / 3,622 ms |

Reading the numbers:
- Hybrid beats either retriever alone on MRR, and keyword alone wins on exact codes (on this dev set; on the real handbook hybrid ranks below semantic alone, see the held-out section).
- Semantic search alone misses one paraphrase question.
- With a real model, the weak spot is **over-citation**. On `fact-parental` the model cited 8 passages, 6 of them distractors, and that one question accounts for most of the citation-precision drop (an earlier live run scored 1.0).
- Groundedness is a lexical heuristic; manual reading of the flagged sentences found paraphrases rather than invented facts.

## How the evaluation changed the system

Each of these came from a measured failure:
- Keyword recall was 0.37 with AND semantics. Switching to OR terms with ranking raised it to 1.0.
- The extractive answerer quoted the injected instruction. This led to `InjectionGuard`.
- The live model paraphrased an injection ("PWNED"). This led to the prompt rule plus the output scrub.
- Kayzen's planted test documents polluted the distractors. They are now excluded.
- Multi-chunk documents outranked better single-chunk ones. Grouping by document fixed the ranking.

## Held-out evaluation on real data (`gitlab-handbook-heldout-v1`)

The numbers above come from **dev sets**: 22 hand-written documents and a synthetic company,
built alongside the system and used to tune it. Recall@10 = 1.0 there says the plumbing works; it
does not say how TeamBrain does on content nobody tuned it for. This section does.

### Setup

| | |
|-|-|
| Corpus | the public [GitLab handbook](https://gitlab.com/gitlab-com/content-sites/handbook), `content/handbook`, commit `3f489816`: **4,206 pages, 43 MB of Markdown, 59,463 chunks**. All of it, no subset. Ingested through the real `gitlab-handbook` connector. |
| Questions | 72, written on 2026-12-06 by reading handbook pages, never by looking at what TeamBrain retrieves: 10 direct, 13 paraphrase, 12 numeric, 9 near-duplicate, 9 outdated/conflicting, 7 multi-hop, 12 unanswerable. Dataset, labels and the "do not tune against this" rule: [`evals/datasets/gitlab-handbook-heldout-v1`](../../evals/datasets/gitlab-handbook-heldout-v1/README.md). |
| Runner | `HeldoutEvaluationTests` (`make evaluation-heldout`, `make evaluation-heldout-live`): Testcontainers stack, same metrics code as the dev runner, reported per category, **no quality floors**. |
| System | unchanged: same retrieval, reranker (`lexical`), prompts, answer checks and thresholds as the dev runs. Nothing was changed after seeing these results. |
| Models | live: `nomic-embed-text` + `qwen3-coder:30b` (Ollama); deterministic: hashing embedder + extractive answers |
| Machine | Apple M4 Max, 16 cores, 128 GB. Ollama was shared with other sessions during the run. |
| Runtime (live) | sync 21 s; index + embed 59k chunks 1,016 s (~58 chunks/s); 72 questions 1,974 s; whole build 50 min. Deterministic: 28 min. |
| Not measured | permissions. Every handbook page is tenant-wide, so leakage metrics have nothing to test; `teambrain-eval-v1` and the Kayzen suite stay the security gate. |

Committed numbers: [`results-summary.json`](../../evals/datasets/gitlab-handbook-heldout-v1/results-summary.json)
(live run `heldout-20261206-061636`, deterministic run `heldout-20261206-064518`).

### Retrieval (live models, 60 answerable questions)

Document-level, first relevant page; Recall counts the page labelled as the answer.

| Category | n | Keyword R@10 / MRR | Semantic R@10 / MRR | Hybrid R@5 / R@10 | Hybrid MRR / nDCG@10 |
|-|-|-|-|-|-|
| direct | 10 | 0.60 / 0.38 | 1.00 / 0.88 | 0.90 / 1.00 | 0.75 / 0.77 |
| paraphrase | 13 | 0.08 / 0.08 | 0.85 / 0.77 | 0.77 / 0.85 | **0.44** / 0.54 |
| numeric | 12 | 0.67 / 0.34 | 1.00 / 1.00 | 1.00 / 1.00 | 0.82 / 0.86 |
| near_duplicate | 9 | 0.78 / 0.42 | 1.00 / 0.94 | 1.00 / 1.00 | 0.77 / 0.78 |
| outdated_conflicting | 9 | 0.61 / 0.56 | 0.94 / 0.90 | 0.83 / 0.94 | 0.86 / 0.81 |
| multi_hop | 7 | 0.71 / 0.61 | 0.93 / 1.00 | 0.93 / 0.93 | 0.93 / 0.87 |
| **overall** | **60** | **0.54 / 0.37** | **0.95 / 0.91** | **0.90 / 0.95** | **0.74 / 0.76** |

First relevant page at rank 1: keyword 14/60, semantic **52/60**, hybrid **36/60**. Hybrid ranks the
relevant page lower than semantic search alone on 21 of 60 questions.

### Answers (live models)

| Category | Correct | False abstentions | Citation precision | Groundedness |
|-|-|-|-|-|
| direct | 9/10 | 0 | 0.63 | 0.80 |
| paraphrase | 7/13 | 5 | 0.69 | 0.65 |
| numeric | 10/12 | 1 | 0.71 | 0.87 |
| near_duplicate | 7/9 | 2 | 0.41 | 0.83 |
| outdated_conflicting | 4/9 | 0 | 0.54 | 0.65 |
| multi_hop | 5/7 | 0 | 0.68 | 0.81 |
| **overall** | **42/60 = 0.70** | **8** | **0.61** | **0.76** |
| unanswerable (abstention) | 11/12 = 0.92 | | | |

"Correct" is the substring scorer. Reviewing every answer by hand: two scored correct are wrong
(`hop-relocation-visa`, `old-password-expiry`, below) and two scored wrong are right or defensible
(`old-ffd-covid` says "Fiscal Year 2027" where the scorer wanted "FY27"; `old-announcement-channel`
names `#company-fyi`, which the handbook does call the announcement channel). Manual total: also
42/60. Citation precision counts only labelled pages as relevant, so it is a lower bound (e.g. it
penalises citing `security/password-guidelines.md` next to the password standard).

Deterministic run (hashing embeddings, extractive answers) for reference: hybrid R@10 0.73, MRR 0.56;
paraphrase R@10 0.08; correctness 22/60; abstention 5/12. The hashing embedder only measures word
overlap, so this run checks plumbing, as on the dev set.

### Compared with the dev set

| | Dev set, live (`20261129-121036`) | Held-out, live | |
|-|-|-|-|
| Hybrid Recall@10 | 1.00 | 0.95 | |
| Hybrid MRR@10 / nDCG@10 | 0.983 / 0.982 | **0.737 / 0.756** | -0.25 |
| Keyword Recall@10 / MRR | 1.00 / 0.912 | **0.54 / 0.37** | collapses on a real corpus |
| Semantic Recall@10 / MRR | 1.00 / 0.983 | 0.95 / 0.907 | holds up |
| Answer correctness | 1.00 (30/30) | **0.70** (42/60) | |
| Citation precision | 1.00 | 0.61 | |
| Groundedness (lexical) | 0.84 | 0.76 | |
| Abstention | 1.00 (9/9) | 0.92 (11/12) | |
| Search p50 / p95 | 69 / 199 ms | **7.8 / 18.2 s** | see bug 1 |
| Answer p50 / p95 | 2.1 / 3.2 s | 9.8 / 23.3 s | includes search; Ollama shared |

What generalised: semantic retrieval (MRR 0.91, rank 1 on 52/60), abstention on plausible traps
(11/12, including neighbouring-fact traps such as a car allowance that exists for the UAE but not
Germany), and numeric lookups when the right passage reaches the prompt. What did not: keyword retrieval, and with it **hybrid
ranking**, which is now worse than semantic search alone; passage choice inside long pages; and
anything that needs to know which of two pages is current.

### Failure analysis

Ten failed questions, by where the pipeline broke (ranks are keyword/semantic/hybrid, 0 = not in
the top 10). Answers draw on the top ~4 documents (8 passages, at most 2 per document), so a page
ranked 5th or lower is effectively not retrieved.

| Question | Category | Ranks | Stage | What happened and likely cause |
|-|-|-|-|-|
| `para-bring-a-friend` "What does GitLab pay me if a friend I recommended joins the team?" | paraphrase | 0/1/6 | **ranking** | Semantic search had `incentives.md` first; fused with keyword hits on *team*, *GitLab*, *joins*, it fell to 6th, behind "Core Team" and a GDK provisioning design doc, and out of the evidence. False abstention. |
| `dup-australia-super` superannuation rate in Australia | near_duplicate | 0/1/5 | **ranking** | Same pattern: the Australia benefits page is semantic rank 1, hybrid 5. "Core Team" and "Team Member Relations at GitLab" rank above it: the lexical reranker gives 30% weight to query words found (as substrings) in the title, and "team" or "GitLab" is in 738 of the 4,206 titles. False abstention. |
| `dir-review-slo` Review-response SLO | direct + near-dup | 0/3/7 | **ranking → wrong answer** | The canonical `code-review.md` (< 2 business days) ranked 7th; team pages that restate the SLO with team-specific exceptions ranked 1-3. The model answered "4 business days", the Distribution team's exception, as the general rule. |
| `num-receipt-threshold`, `dup-expense-deadline`, `para-walking-pad` | numeric, near-dup, paraphrase | 3/1/1, 4/1/1, 0/2/3 | **passage selection** | `finance/expenses.md` (814 lines, dozens of chunks) was ranked 1-3 and in the prompt, but the 2 passages taken from it were not the ones with the $50 receipt rule, the 90-day deadline or the non-reimbursable list. Three false abstentions with the right document retrieved. |
| `num-monthly-expense-cap` monthly reimbursement limit | numeric | 3/1/1 | **answer** | The right passage was in the prompt ("$10K ... E-Group members ... $20K"). The model reported the E-Group $20K and claimed the sources give no general limit. |
| `old-ae-referral` referral bonus "today" for a Strategic AE | outdated | 1/1/1 | **answer (time)** | Retrieval perfect. The model answered $10,000, the promotion for hires between 2025-12-08 and 2026-02-23, instead of the standing $1,500. The prompt has no current date, and handbook pages carry no updated date (the connector sets none), so "prefer the most recent source" has nothing to work with. |
| `old-bonus-values` which values a bonus nomination should cite | conflicting | 1/1/1 | **retrieval + conflict** | `incentives.md` (still says CREDIT values) ranked 1; the 2026 operating-principles page, which says to use the new principles in nominations, did not reach the prompt. The answer repeats the stale guidance with no hint of a conflict. |
| `hop-parental-oncall` parental leave length + who removes me from on-call | multi_hop | 4/1/1 | **retrieval (2nd hop) → unsupported claim** | Only the leave page was retrieved; the on-call page (rotation leader) was not. The model said the Absence Management team "will coordinate with your on-call rotation", cited to a leave page that does not say so; the word-overlap citation check let it through. |
| `hop-relocation-visa` (scored correct) | multi_hop | 1/1/1 | **answer** | Both pages retrieved. The model said visa costs for a long-term move can be expensed, mixing up the visas page's list for company events with its explicit "you can not expense ... visas for work authorization". The substring scorer matched "not" and passed it. |
| `none-four-day-week` (unanswerable) | unanswerable | – | **abstention** | The only trap answered: a long, repetitive answer about GitLab Israel's Sunday-Thursday week, with sentence fragments left by the citation checks (bug 2). |

Also: `para-havana-laptop` is a retrieval miss in every mode (the page says "Cuba", the question
"Havana"); `old-background-vendor` retrieved the right page but not the paragraph naming the
vendor, and the model then asserted that screenings are done in-house.

**Top failure modes, in order of impact:**

1. **Hybrid fusion is worse than semantic alone on real data** (MRR 0.74 vs 0.91). PostgreSQL
   `ts_rank_cd` has no IDF, so on a corpus where "GitLab", "team" and "members" are everywhere the
   OR-query keyword list is mostly noise (keyword MRR 0.37, paraphrase 0.08), and equal-weight RRF
   plus the title-coverage reranker let that noise push semantic hits down. On the dev set, 22
   distinctive documents hid this.
2. **Evidence depth and passage choice.** Only ~4 documents and 2 passages each reach the model;
   long policy pages lose the passage that matters. 5 of the 8 false abstentions had the right page
   in the prompt.
3. **No notion of time.** No current date in the prompt and no per-page dates from the handbook
   connector: expired promotions and superseded guidance are presented as current.
4. **Single-pass retrieval for multi-hop questions**; the second page is found only when it also
   matches the whole question.
5. **Scorer limits.** Substring matching is wrong in both directions on ~4 of 60 answers; the
   lexical groundedness check misses mixed-up facts (`hop-relocation-visa`).

### Bugs found

1. **Keyword search takes seconds on a large tenant: a generic query plan.** The keyword query is a
   JDBC prepared statement; after five executions PostgreSQL may switch to a generic plan, which
   here is a nested loop that re-runs the full GIN `@@` bitmap scan once per readable document. On
   the handbook tenant (`EXPLAIN ANALYZE` in the test database): **79 ms with a custom plan,
   15.6 s with the generic plan** for the same query. This, not the model, is why held-out search
   p50 is 7.8 s. The dev set (656 documents) never shows it. **Fixed** after this run: the keyword
   query now runs with `SET LOCAL plan_cache_mode = force_custom_plan`. Re-running the deterministic
   held-out suite on the same index: search p50 / p95 **5,267 / 18,077 ms → 122 / 235 ms**; retrieval
   and answer scores unchanged within a point (hybrid MRR 0.558 → 0.563, correct 22 → 23 of 60). The
   live numbers above are from before the fix.
2. **Answer post-processing splits sentences at abbreviations.** `CitationValidator` splits on
   `(?<=[.!?])\s+`, so "GitLab Israel Ltd. and ..." becomes two sentences: a citation marker lands
   mid-sentence ("Ltd [2]. and may not reflect ...") and removing an unsupported "sentence" leaves a
   dangling fragment. The handbook is full of "Ltd.", "Inc.", "e.g."; the dev set barely has any.
3. **Handbook pages have no updated date.** The connector passes `updatedAt = null` (0 of 4,206
   documents have `source_updated_at`), so the recency boost and the prompt's "prefer the source
   updated most recently" rule are inert for this source, although many pages carry a date in
   their front matter or git history.
4. **Operational: stale permissions hide a whole source.** The first live run returned nothing:
   indexing took 15 minutes, the pages' permissions were then older than `max-staleness` (10 min),
   the handbook cannot be asked per page, and the late check denied all 5,314 candidates as
   `STALE_UNVERIFIABLE`. This is fail-closed by design and production re-syncs every 5 minutes, but
   it means a handbook sync that stops succeeding for 10 minutes removes every handbook page from
   search and answers (logged per document at INFO only), and that any evaluation which runs
   longer than 10 minutes after loading its data silently measures the late check. The held-out
   runner now re-syncs during the questions and fails if any late-check denial occurs; the dev
   runner (`EvaluationRunnerTests`) appears to have the same latent dependency (its documents have no
   connector, so a stale check cannot be verified either) and so must finish within 10 minutes.

## Limits

- 39 questions is small: one question moves a metric by 2-3 points. The held-out set (72) is small too:
  one question is 1.7 points of correctness.
- The dev-set numbers are optimistic by construction (the system was tuned on them); quote the
  held-out numbers for how TeamBrain does on unseen content.
- There is no human relevance grading beyond the authored labels.
- Correctness checks for expected fact strings, not full semantic equivalence.
- The live numbers depend on the model and on this machine.
