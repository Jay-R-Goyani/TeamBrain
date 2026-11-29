# Learning guide: M3, permissions you can prove

Each idea: what it is, why TeamBrain needs it, where it lives, and a small example.

## Principal

**What.** A name for someone, or a set of people, that a permission can be given to. In TeamBrain
it's a string like `g:kayzen:eng` (group `eng` in tenant `kayzen`).
**Why.** Sources speak different languages (Drive accounts, Slack channels, Jira roles). Turning all
of them into one kind of string lets one check work everywhere.
**Where.** `permissions/Principal.java`.
**Example.** `u:kayzen:priya@kayzen.tech`, `s:kayzen:slack:C0123` (members of a Slack channel),
`t:kayzen:all` (everyone at Kayzen). `Principal.normalize(" u:kayzen:Priya@Kayzen.tech")` gives
`u:kayzen:priya@kayzen.tech`.

## ACL (access control list)

**What.** The list of principals allowed to read a document. TeamBrain's ACLs are "OR" lists: one
match is enough; an empty list means nobody.
**Why.** It's stored with each document, so deciding access is a lookup, not a call to the source.
**Where.** `document.acl`; `permissions/Acl.java`.
**Example.** `["g:kayzen:hr", "u:kayzen:ceo@kayzen.tech"]`: HR and the CEO. Confluence's "space AND page
restriction" is turned into a plain list at sync time (the intersection), never into something wider.

## Identity mapping

**What.** Connecting "Slack user U123" to "TeamBrain user Priya".
**Why.** Documents name source accounts; people log in as TeamBrain users. A wrong link shows one
person's documents to another.
**Where.** `identity/SourceIdentities.java`.
**Example.** Slack says U123's verified email is `priya@kayzen.tech` and exactly one TeamBrain user has
it → mapped. Same display name "Priya S." → never mapped. Two Slack accounts both verified as
`priya@kayzen.tech` → neither is mapped; an admin chooses.

## Nested groups

**What.** Groups inside groups: `eng-payments` is part of `eng`, and the `guild` group contains
`eng-payments`.
**Why.** Real organisations share with the big group; members sit in small ones.
**Where.** `group_member.member_group_id`, `user_group.parent_group_id`, `source_membership`.
**Example.** Ravi is in `eng-payments`. A document shared with `g:kayzen:eng` must be readable by him.

## Recursive SQL

**What.** A query that keeps applying itself to its own results until nothing new appears
(`WITH RECURSIVE`).
**Why.** We don't know how deep the nesting goes. `UNION` (not `UNION ALL`) throws away rows already
seen, so even groups that contain each other stop.
**Where.** `identity/Users.java` (`access`).
**Example.**
```sql
WITH RECURSIVE groups(id) AS (
  SELECT group_id FROM group_member WHERE member_user_id = :me      -- my groups
  UNION
  SELECT e.parent FROM edges e JOIN groups g ON e.child = g.id)    -- their parents, and theirs...
SELECT * FROM groups;
```
With A ⊂ B ⊂ A: round 1 finds A, round 2 B, round 3 A again (dropped), done.

## PostgreSQL array overlap and GIN indexes

**What.** `acl ?| ARRAY['g:kayzen:eng','t:kayzen:all']` asks "does the JSON array contain any of these?".
A GIN index stores, for every principal, which rows contain it, like the index at the back of a book.
**Why.** Filtering must happen in the database (we never fetch everything and filter in Java), and it
must be fast for thousands of documents.
**Where.** `documents/internal/DocumentReads.java`, index `document_acl_visible_idx` (V8).
**Example.** The old index used `jsonb_path_ops`, which can't answer `?|`. V8 switched to the default
`jsonb_ops`. In Java it's written `??|` because JDBC treats `?` as a parameter.

## Early filtering

**What.** Removing documents the user can't see *inside the query* that finds candidates.
**Why.** Anything that never leaves the database can't leak. It's also how search (M4) will work.
**Where.** `DocumentAccess.visibleDocuments`.
**Example.** Priya searches "travel"; the SQL already contains `tenant_id = kayzen AND acl ?| her
principals AND deleted_at IS NULL`.

## Late checking

**What.** A second, independent check on one document right before its content is used.
**Why.** Between the list and the use, things change; and a bug in one check shouldn't be enough to
leak. The late check also looks at how old the permissions are.
**Where.** `DocumentAccess.canRead`, rules in `permissions/AccessPolicy.java`.
**Example.** The list showed a Drive file; its permissions were last confirmed 25 minutes ago, so
`canRead` asks Drive, learns Priya was removed, answers `REVOKED_AT_SOURCE`, and stores the new ACL.

## Fail closed

**What.** When unsure, say no.
**Why.** A missing answer must show up as a missing result, never as an extra one.
**Where.** Everywhere: `AccessPolicy` (every branch but one denies), quarantine (V7 constraint),
`DocumentAccess` (exceptions → `ERROR`), the source check (timeout → deny).
**Example.** Drive takes 450 ms to answer and the budget is 200 ms → `SOURCE_TIMEOUT`, denied.

## Permission cache

**What.** Keeping each user's computed principal set in Redis for 5 minutes.
**Why.** Expanding nested groups for every search is wasteful; cached lookups take ~0.7 ms (p95)
instead of ~5 ms.
**Where.** `permissions/internal/PrincipalCache.java`.
**Example.** Key `teambrain:permissions:principals:<tenant>:<user>`, value: the sorted list plus the
generation numbers it was computed under. Redis down → computed from PostgreSQL, still correct.

## Cache invalidation

**What.** Throwing away cached sets when the facts behind them change.
**Why.** Otherwise a removed user keeps access until the cache expires.
**Where.** `identity` publishes `AccessChange` events; `permissions/internal/AccessChangeListener`.
**Example.** Priya leaves a Slack channel → the sync publishes `MembershipChanged({priya})` →
after commit her entry is deleted and her generation bumped → her next request recomputes. Measured:
access gone 56–84 ms after the sync starts (p50–p95, fake Slack).

## Permission freshness

**What.** How recently TeamBrain confirmed a document's ACL with the source.
**Why.** Stored ACLs can be wrong if the source changed and we haven't synced. Old ACLs are re-checked.
**Where.** `document.acl_observed_at`, `sync_cursor.permissions_synced_at`, `AccessPolicy` (`STALE`).
**Example.** A Jira issue whose project permissions were last confirmed by a reconcile 40 minutes
ago is stale (limit 10 minutes), so reading it triggers a check with Jira first.

## Property-based testing

**What.** Instead of writing examples by hand, describe the *kind* of input and let a tool (jqwik)
generate hundreds of random ones, then check a rule that must always hold. When it fails, jqwik
shrinks the input to the smallest failing case.
**Why.** Permission bugs hide in combinations nobody thinks to write down (a cycle plus a disabled
user plus an alias email...).
**Where.** `PermissionLeakPropertyTests`.
**Example.** Rule: "production never grants what the oracle denies". 115 random worlds, ~19,000
checks per run, 0 leaks. When a deliberately broken version ignored nested groups, the suite failed
and printed a two-group world showing it.

## Oracle testing

**What.** Comparing the real system with a separate, simple implementation that's obviously right
(the oracle).
**Why.** Asserting against hand-written expectations only tests what you thought of. If the oracle
reuses production code, it repeats production's bugs, so it must be independent.
**Where.** `PermissionOracle` (loops over in-memory sets, no SQL, no cache) and `truth.json` from the
Python generator (`KayzenTruthOracleTests`).
**Example.** 200 Kayzen users × 2,000 objects: production's visibility equals the generator's reader
lists for all 400,000 pairs.

## Tenant isolation

**What.** One customer can never see, resolve or affect another's data.
**Why.** TeamBrain is multi-tenant; a cross-tenant leak is the worst kind.
**Where.** `tenant_id` in every query; the tenant inside every principal; tenant + user in cache keys
and entries; composite foreign keys (`(id, tenant_id)`).
**Example.** Tenants `kayzen` and `globex` both have a group `eng` and a user `sam@x.test`. Their
principals are `g:kayzen:eng` vs `g:globex:eng`, so even a document row wrongly naming kayzen's group in
globex's tenant is invisible to both (tested).

## Mutation testing (how we know the tests work)

**What.** Break the production code on purpose and check that a test fails.
**Why.** A green test suite proves nothing if it would also be green for broken code.
**Example.** 12 injected bugs (skip nested groups, let disabled users in, ignore the tenant, match ACL
entries by prefix...): all 12 caught. Two weren't caught at first, which led to new tests (near-miss
principals like `g0x`, and a document whose ACL names another tenant).

Decision record: [ADR 0004](../adr/0004-permission-enforcement.md).
