# ADR 0004: Permission enforcement (early filter, late check, principal cache)

- **Status:** Accepted
- **Date:** 2026-11-28
- **Milestone:** M3

## Context

M1/M2 store each document's ACL (in source terms) and the identity data needed to resolve it. M3
has to answer "may this user see this document" fast enough to filter search results, correctly
enough that a leak test with thousands of random cases finds nothing, and safely when parts of the
system (Redis, a source API) are unavailable or slow.

## Decision

1. **Effective principals are computed, not stored.** One SQL statement with recursive CTEs
   (`UNION`, cycle-safe) expands TeamBrain groups, the group tree and source groups. Cached per
   user in Redis for 5 minutes with generation counters; invalidated by `AccessChange` events
   published in the identity transaction.
2. **ACLs are matched in PostgreSQL**, `acl ?| principals`, on a partial GIN index, always with the
   tenant id. ACLs are never cached.
3. **Two independent checks**: the early filter (SQL) and the late check (`canRead`, rules as pure
   functions in `AccessPolicy`), which also enforces freshness.
4. **Freshness by confirmation time**: a document is fresh if its ACL was read, or its connector
   completed a run that would have seen any permission change, within 10 minutes. Otherwise the
   late check asks the source with a 200 ms timeout and denies on any failure. The source can only
   narrow the decision.
5. **`documents` owns the read API** (`DocumentAccess`) because only it may read the document
   table; `permissions` owns the rules and principals; `connectors` implements the source check
   behind an interface in `documents` (no dependency cycle).
6. **Proof by an independent oracle**: a jqwik property test over random worlds, plus the Kayzen
   generator's ground truth, plus mutation testing of the suites.

## Alternatives considered

- Materializing each user's expanded groups in a table: faster reads, but every membership change
  becomes a fan-out write and a second source of truth to keep consistent.
- Caching per-document decisions: fast, but revocations would wait for expiry; ACL lookups are
  already index-backed.
- Asking the source on every read: always current, but too slow and fails when a source is down.
- Allowing on source timeout ("fail open" for availability): rejected; availability problems must
  show as missing results, never as extra ones.

## Consequences

- A user can keep access for up to the cache TTL (5 min) only in the narrow case where Redis was
  unreachable during an invalidation and came back before the retry.
- Confluence and Jira documents become stale between reconciles and depend on the source check
  (often slower than 200 ms → denied) unless webhooks keep them fresh. Availability, not security.
- Every future read path must use `DocumentAccess`; `Documents` exposes no reads.
