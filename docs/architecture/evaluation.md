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

Final runs on the M4 code (Apple Silicon laptop, Ollama local):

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
- Hybrid beats either retriever alone on MRR, and keyword alone wins on exact codes.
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

## Limits

- 39 questions is small: one question moves a metric by 2-3 points.
- There is no human relevance grading beyond the authored labels.
- Correctness checks for expected fact strings, not full semantic equivalence.
- The live numbers depend on the model and on this machine.
