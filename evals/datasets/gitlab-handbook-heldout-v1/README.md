# gitlab-handbook-heldout-v1

A **held-out** evaluation set on real, public data: 72 questions over the
[GitLab handbook](https://gitlab.com/gitlab-com/content-sites/handbook) (4,206 Markdown pages,
about 43 MB, ~59,000 chunks once indexed), ingested through TeamBrain's own `gitlab-handbook`
connector.

## The rule: do not tune against this set

This set exists to check that the numbers on the dev sets (`teambrain-eval-v1`, the Kayzen suite)
are not an artefact of TeamBrain having been built and tuned against them.

- **No change to retrieval, ranking, chunking, prompts, answer logic, thresholds, synonyms or model
  choice may be justified by this set.** Justify a change on the dev sets; then run this set to see
  whether it generalises, and report the result either way.
- Do not add the handbook's phrasings to the synonym list, do not add per-question fixes, and do not
  edit questions or labels because the system got them wrong. Fix a label only when the label itself
  is wrong (the page does not say what the label claims), and say so in the commit.
- The runner has **no quality floors** on purpose; a floor on a held-out set turns it into a dev set.
- When the set has been looked at enough that it starts to shape decisions, retire it (`-v2` with
  new questions written by someone who has not seen the failures).

## Pinned data

| | |
|-|-|
| Source | https://gitlab.com/gitlab-com/content-sites/handbook, `content/handbook` only |
| Commit | `3f489816f1fcde506cae1427b280d744ab382621` (also in `dataset.json`) |
| Questions written | 2026-12-06 |
| Licence | handbook content CC BY-SA 4.0 (GitLab); questions and labels written for TeamBrain |

The runner records the commit it actually indexed. At a different commit, pages move and facts
change: the report lists every label it could not find, and the numbers are no longer comparable.
`make handbook-clone` clones `main`; to reproduce exactly, check out the pinned commit in your clone.

## How the questions were written

By reading the handbook pages themselves (people policies, total rewards, finance, security,
engineering on-call and code review, company pages), not by looking at what TeamBrain retrieves.
Every answerable question was checked against the page it is labelled with; a script confirmed that
every labelled path exists at the pinned commit and that each expected fact appears literally in the
labelled pages. No question was changed after the first run.

| Category | n | What it stresses |
|----------|---|------------------|
| `direct` | 10 | the question uses the page's own words |
| `paraphrase` | 13 | low word overlap with the page ("sit on a panel that decides a court case" for jury duty, "buy the shares I have earned the right to purchase" for exercising vested options): semantic retrieval |
| `numeric` | 12 | one specific number or date in a long page (hotel limit, lockout threshold, flight lead time) |
| `near_duplicate` | 9 | many pages compete: 18 pages state parental leave in weeks, country pages differ (India 26 weeks maternity, Germany 16, Korea 10 days paternity), two pages give the 90-day expense deadline |
| `outdated_conflicting` | 9 | the handbook disagrees with itself or carries history: the new mission vs 117 pages still saying "everyone can contribute", the 2026 operating principles vs pages still citing CREDIT values, an expired referral promotion, Coupa vs Zip, a renamed Slack channel, a vendor migration, password expiry vs its exception |
| `multi_hop` | 7 | the answer needs two pages (parental leave + Family and Friends Days, contractor screening + data classification, relocation + visas, ...) |
| `unanswerable` | 12 | plausible but not in the handbook; several are traps where a neighbouring fact exists (car allowance exists for the UAE, not Germany; pet insurance for the US, not Germany; internet/electricity allowances for Mexico and Poland, not the US; a sabbatical only for UAE national service) |

## Labels

`questions.json`, same shape as `teambrain-eval-v1` minus tenants and askers (one reader, every page
readable by the whole tenant):

- `relevant`: connector external ids (repository-relative paths, e.g.
  `content/handbook/finance/expenses.md`). `2` = the page that answers it; Recall@k counts only
  these. `1` = another page that also states the fact or helps; it counts for MRR, nDCG and citation
  precision. Where many pages state the same fact, the canonical policy page is `2` and the others
  that were found by reading are `1`; pages nobody labelled count as irrelevant, so precision-style
  metrics are a lower bound.
- `expect`: substrings (case-insensitive) a correct answer contains; any one of each inner list.
- `answerable: false`: the system should answer "not enough information".

## No permission metrics here

The handbook is public: the connector gives every page a tenant-wide ACL, so leakage, unauthorized
retrieval and cross-tenant metrics have nothing to measure. The security gate stays
`teambrain-eval-v1` (`make evaluation`) and the Kayzen suite (`make evaluation-kayzen`). There are no
prompt-injection documents in this set either.

## Running

```sh
make handbook-clone            # once
make evaluation-heldout        # deterministic hashing embedder + extractive answers (plumbing sanity)
make evaluation-heldout-live   # Ollama: nomic-embed-text + qwen3-coder:30b
```

`TB_HELDOUT_SECTIONS=people-group,total-rewards` indexes only those top-level folders (questions
labelled outside them are skipped and listed). Reports go to `evals/results/heldout-<run>/`
(git-ignored); the committed summary of the published run is [`results-summary.json`](results-summary.json).
