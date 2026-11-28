# evals

Offline evaluations. **Not implemented yet.**

Planned suites:

- **Permission leakage** — for each test user, verify that search results, answers,
  citations, and people results contain nothing they cannot access. Any leak fails
  the run.
- **Retrieval quality** — recall/precision of hybrid search on labelled queries.
- **Answer quality** — groundedness and citation correctness.

Results are written to `evals/results/` (git-ignored). `make eval` will run these
once implemented.
