# ADR 0002: Connector sync model

- **Status:** Accepted
- **Date:** 2026-11-28
- **Milestone:** M1-G

## Context

TeamBrain will pull from many sources (Drive, Confluence, Jira, Slack, GitHub, ...). Each source
pages differently, fails differently and models permissions differently. Whatever we store must
keep the source's ACL, must not regress when pages are replayed or arrive out of order, and must
tell the rest of the system what changed, reliably.

## Decision

1. **Thin connectors, one shared engine.** Connectors implement `fetch(cursor) -> page` and
   translate documents and ACLs. Storage, cursor persistence, retries, locking and events live
   in one `SyncEngine`, so every connector gets the same guarantees.
2. **Opaque cursor saved after every page.** Resume = refetch from the last saved cursor.
3. **Per-document monotonic versions + version guard.** Identity is `(tenant, source,
   external_id)`. A write is applied only if its version is strictly newer; deletions are
   versioned tombstones. Replays and stragglers become no-ops.
4. **ACL stored with every document** as principals (`t:`/`g:`/`u:`), groups unexpanded.
   Unknown permissions map to an empty ACL (nobody), never to tenant-wide.
5. **Raw content in object storage** under version-specific keys; metadata and ACL in Postgres.
6. **`DocumentChanged` via the Spring Modulith event registry** (outbox) to Kafka
   `connector.changes`, keyed by document identity, only on real changes.
7. **Plain JDBC (`JdbcClient`)**, no JPA: the version-guarded writes are explicit SQL.
8. **Postgres advisory locks** for one-sync-per-connector instead of ShedLock: we already have
   Postgres, the lock is per connector rather than per scheduled method, and it is released
   automatically if the holder dies.

## Alternatives considered

- Connectors writing to storage directly: duplicates the hard parts in every connector.
- Last-write-wins without versions: replays and out-of-order pages could roll content back.
- Expanding groups into user lists at ingest: every membership change would rewrite documents,
  and nested groups would be flattened into stale copies.
- Publishing to Kafka directly in the write path: a crash between commit and send loses events.
- ShedLock: works, but locks a scheduled task rather than a specific connector and adds a table
  and a dependency for something Postgres does natively.

## Consequences

- Sources without native versions need a synthetic monotonic version (the handbook uses the
  sync pass's start time).
- `source` = connector type, so a tenant can have only one connector per type for now.
- Delivery to Kafka is at-least-once; consumers dedupe on `(documentId, sourceVersion)`.
- Old object versions accumulate; retention is a later decision.
- Each running sync holds one DB connection for its lock.
