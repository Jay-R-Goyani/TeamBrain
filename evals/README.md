# evals

Offline evaluation of search and answers. Implemented in M4.

| Command | Models | Use |
|---------|--------|-----|
| `make evaluation` | deterministic: hashing embedder, extractive answers | CI gate; repeatable anywhere |
| `make evaluation-live` | Ollama: `nomic-embed-text` + `TB_EVAL_LLM_MODEL` (default `qwen3-coder:30b`) | real quality numbers on your machine |
| `make evaluation-heldout` | deterministic, on the real GitLab handbook | held-out plumbing sanity (needs `make handbook-clone`) |
| `make evaluation-heldout-live` | Ollama, on the real GitLab handbook | held-out quality numbers; measurement only |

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

## Held-out set: `gitlab-handbook-heldout-v1`

The two sets above are **dev sets**: TeamBrain was built and tuned while looking at them, so their
near-perfect numbers say little about new data. [`datasets/gitlab-handbook-heldout-v1`](datasets/gitlab-handbook-heldout-v1)
is held out: 72 questions written by reading the real public GitLab handbook (4,206 pages, ~59,000
chunks), ingested through the real `gitlab-handbook` connector, across direct, paraphrase, numeric,
near-duplicate, outdated/conflicting, multi-hop and unanswerable questions.

- **Do not tune against it.** Changes to retrieval, ranking, prompts or answers are justified on the
  dev sets; the held-out set only reports whether they generalise. The runner has no quality floors.
- Published live run (full handbook, 59,463 chunks): hybrid Recall@10 0.95 but MRR 0.74 (semantic
  alone 0.91, keyword alone 0.37), answer correctness 0.70 (42/60), abstention 11/12, citation
  precision 0.61; dev set: MRR 0.98, correctness 1.0. Failure analysis and bugs found:
  [evaluation.md](../docs/architecture/evaluation.md#held-out-evaluation-on-real-data-gitlab-handbook-heldout-v1).
- Same metrics, reported per category. No permission metrics: every handbook page is tenant-wide,
  so the dev sets remain the security gate.
- Runner: `apps/core/src/test/java/com/teambrain/evaluation/HeldoutEvaluationTests.java` (tag
  `heldout`, Gradle task `evaluationHeldout`). Output: `results/heldout-<run>/`. The published run's
  numbers are committed in
  [`datasets/gitlab-handbook-heldout-v1/results-summary.json`](datasets/gitlab-handbook-heldout-v1/results-summary.json).

Methodology and results: [docs/architecture/evaluation.md](../docs/architecture/evaluation.md).
