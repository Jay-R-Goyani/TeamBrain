# ADR 0010: Sensitive-data worker on Kafka

- **Status:** Accepted
- **Date:** 2026-12-06
- **Milestone:** post-M6

## Context

Core has published `DocumentChanged` to the Kafka topic `connector.changes` since M1 (Spring Modulith
outbox), but nothing consumed it: indexing reacts to the in-process event and ADR 0005 kept parsing
and embedding in core. The architecture always planned a Python sensitive-data worker so that
credentials and personal data in company documents can be found. It is the first worker, so it also
sets how workers authenticate, what they may read and how they report.

## Decisions

1. **A Python worker consumes `connector.changes`** (group `sensitive-data`) instead of a core
   module scanning in-process: detection rules are pattern- and NLP-heavy, the Python ecosystem
   (Presidio, spaCy) is where that grows, and it scales and fails independently of core.
2. **It scans indexed passages, read through core, not the raw object.** Indexing keeps no full
   extracted text, only chunks; scanning the chunks means the worker sees exactly what search,
   previews and answers can show, without a second Tika/OCR pass. Locations are passage numbers,
   which the preview can open. Indexing is asynchronous, so core answers **409 + Retry-After** until
   the event's version is indexed.
3. **Not a second "document indexed" event.** It would need another outbox entry per indexing pass
   (including re-indexes that change nothing), leave `connector.changes` without a consumer, and
   couple the worker to indexing internals. The 409 contract keeps the timing knowledge in core and
   is cheap: a document usually waits one retry.
4. **Non-blocking retries, at-least-once.** A waiting document is retried with backoff in memory
   while later events of the partition are processed; offsets are committed only up to the lowest
   unfinished one. Reports are idempotent `PUT`s keyed by document and scanned version; older ones
   are ignored. A document not indexed within a bounded time is given up on (logged).
5. **Machine identity:** a confidential Keycloak client `teambrain-worker` (client credentials) whose
   service account holds the realm role `teambrain-worker`; core requires both role and client
   (`azp`), like the platform admin API. The internal API (`/api/v1/internal/**`) takes the tenant
   from the event, not a token claim; documents of another tenant are not found. Text reads are
   audited.
6. **Store types, counts and passage numbers, never values.** A new module `sensitive` owns the
   worker API; the tables live behind the `documents::sensitive` named interface (they join
   documents and chunks), usable by `sensitive` only. Workspace admins see findings of their tenant,
   with titles only for documents they can read.

## Consequences

- Kafka now has a real consumer; the topic's at-least-once contract and per-document key ordering are
  relied on.
- One more deployable (optional compose profile `workers`) and one more secret
  (`TEAMBRAIN_WORKER_CLIENT_SECRET`).
- Documents whose indexing fails for good, or that are re-indexed without a new version, aren't
  (re-)scanned until their next change.
- Findings are informational; acting on them (excluding or redacting content) is a separate,
  later decision.
