# evals

Offline evaluation of search and answers. Implemented in M4.

| Command | Models | Use |
|---------|--------|-----|
| `make evaluation` | deterministic: hashing embedder, extractive answers | CI gate; repeatable anywhere |
| `make evaluation-live` | Ollama: `nomic-embed-text` + `TB_EVAL_LLM_MODEL` (default `qwen3-coder:30b`) | real quality numbers on your machine |

- Dataset: [`datasets/teambrain-eval-v1`](datasets/teambrain-eval-v1): 22 curated documents in two
  fictional companies (with group-restricted, private, outdated, conflicting and prompt-injection
  documents) and 39 labelled questions; the generated Kayzen corpus is added as distractors when
  present (`make kayzen-generate`).
- Metrics: Recall@5/10, Precision@5, MRR@10, nDCG@10 for keyword, semantic and hybrid retrieval;
  answer correctness, citation precision, groundedness, unsupported sentences, abstention; security
  (unauthorized retrieval/context/citation, cross-tenant leakage, prompt-injection success).
- Output: `results/<run>/report.md` and `results.json` (git-ignored); `results/latest.txt` names
  the newest run.
- Runner: `apps/core/src/test/java/com/teambrain/evaluation/EvaluationRunnerTests.java`.

Methodology and results: [docs/architecture/evaluation.md](../docs/architecture/evaluation.md).
