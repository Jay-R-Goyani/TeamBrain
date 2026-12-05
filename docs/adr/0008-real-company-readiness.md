# ADR 0008: Real-company readiness (people, sources, counts, summaries, live actions)

- **Status:** Accepted
- **Date:** 2026-12-05
- **Milestone:** post-M6 hardening

## Context

M1–M6 were proven on the Kayzen demo. Connecting a real organisation exposed gaps: no way to load its people
except the demo seed; Confluence/Jira late checks timing out (documents hidden); Drive group shares granting nobody;
no OCR; questions about numbers ("how many…") and whole topics beyond eight passages; English-only retrieval; a
rule-only planner; simulated-only actions; one connector per source type.

## Decisions

1. **People.** A workspace directory import (CSV/JSON) and opt-in just-in-time accounts on first sign-in
   (verified email, tenant claim). Neither re-binds an address already bound to another subject. Source accounts
   map by verified email, now also right after a just-in-time sign-up (`SourceIdentities.remapEmail`).
2. **Late checks** get per-source timeouts, run a result page in parallel (`DocumentAccess.canReadAll`), and a
   timed-out check finishes in the background (bounded) and stores the answer. A source answer still only narrows.
3. **Drive groups**: optional Admin Directory read (`syncGroupMembers`); members replace the stored list per group;
   a refused directory changes nothing.
4. **Counts are computed, not generated.** `SearchService.count` counts fresh documents in SQL under the search
   predicate and late-checks stale ones (up to 300, then "partial"). The agent writes the number itself
   (`AnswerService.Computed`): a model's number would be dropped by citation validation, rightly.
5. **Summaries** read up to 40 passages in prompt-sized batches; each batch's notes and the combined text are
   validated like any answer; if combining fails validation, the validated notes are the answer.
6. **Multilingual** is configuration (`paraphrase-multilingual`, 768-d, no migration) plus an answer-language rule.
7. **Model planner** (opt-in): only for requests the rules don't recognise; the model sees the request only, picks
   from five read-only tools, at most four calls, parsed strictly; failure means "no plan".
8. **Live actions** (opt-in `action-mode: live`): `ActionExecutor` becomes the agents module's public API; the live
   Jira executor lives in `admin`, which may use both `agents` and `connectors` (neither may use the other). The
   only source write is `IssueWriter.createIssue`, guarded by a per-action label against duplicates. Slack stays draft-only.
9. **Source keys** (V17): each connector has `source_key` (the type, or `<type>.<name>` for further ones), used as
   `document.source` and in its principals. Existing data keeps `source_key = type`.

## Consequences

- `ProductionGuard` accepts `live`; turning it on is a deliberate deployment decision.
- Principal source parts may contain one `.` (`s:acme:jira.eu:g-dev`).
- The graph extractor and the web app read a source's type from its key.
- Counts over stale Confluence/Jira documents cost source calls; webhooks keep that small.
- Jira's search index lags new issues by seconds: the duplicate guard relies on retries coming after the execution
  timeout (20 s), which they do.
