# Permissions

How TeamBrain decides whether a user may see a document. Built in M3 on top of the ACLs and
identities the connectors store (M1, M2); everything that shows content to users from M4 on
(search, answers, people, agents) must go through it.

Rules that hold everywhere:

- **Fail closed.** Unknown user, disabled user, suspended tenant, missing or malformed ACL,
  quarantined permissions, deleted document, permissions too old to trust with no way to
  re-check, a source that times out or errors, a database error: all **deny**. There is no
  "allow by default" path, and tenant-wide access is never a fallback.
- **Tenant isolation** is enforced in three independent places: every query filters by
  `tenant_id`; every principal string contains the tenant slug; cache keys and cache entries
  carry the tenant id and are checked on read.
- **Two checks.** An early filter in SQL (what may appear in a list) and a late check right
  before content is used (is it still allowed right now).

## Principals

A principal is a string naming someone, or a set of people, that an ACL can grant access to.
The tenant is part of every principal, so the same group key or email in two tenants never
collides.

| Principal | Who | Comes from |
|-----------|-----|-----------|
| `t:<tenant>:all` | every active user of the tenant | sources that shared with everyone (see below) |
| `g:<tenant>:<group key>` | members of a TeamBrain group, incl. nested groups and subgroups | Kayzen / identity import |
| `u:<tenant>:<email>` | one TeamBrain user | Kayzen / identity import |
| `i:<tenant>:<source>:<id>` | one account at a source (Slack user, Atlassian account, Google account) | connectors |
| `s:<tenant>:<source>:<id>` | a source group: Google/Confluence/Jira group, Slack channel members, the Slack workspace, or an opaque principal (`role:…`, `domain:…`, `anyone-with-link`, `application-role:…`) that nobody resolves to | connectors |

`Principal` (`permissions`) creates, parses, validates and normalizes them: whitespace trimmed,
`u:` emails lower-cased, source ids kept exactly (Slack and Drive ids are case-sensitive).
Display names never appear in principals.

`u:` uses the email because that's the identity import's stable key and unique per tenant
(database constraint). Real connectors use `i:` with the source's immutable account id instead,
so a re-used email address never inherits a former employee's source access. The remaining
caveat is the converse: a `u:` grant follows the address, so if an email is reassigned to a new
person, grants written for the previous holder apply to them.

## Effective principals: `principalsOf(user)`

`AccessPrincipals.principalsOf(UserRef)`. A `UserRef` is always *(tenant id, user id)*; a user id
looked up under another tenant is "unknown user".

1. Load the user and their tenant. Unknown user, disabled user or suspended tenant → an empty set
   with that status (and every check denies).
2. Add `u:<tenant>:<email>` and `t:<tenant>:all`.
3. Add every TeamBrain group the user is in: direct `group_member` rows, then repeatedly the
   parent (`parent_group_id`) and every group that contains a group already found
   (`group_member.member_group_id`).
4. Add `i:` for each **active** source account mapped to the user.
5. Add `s:` for each source group those accounts are in, then repeatedly every **active** source
   group containing one already found.
6. Deduplicate, sort, return an immutable list.

Steps 1–5 are one SQL statement (`Users.access`) with two recursive CTEs. They use `UNION`, which
drops rows already produced, so a group reached twice, or groups that contain each other, are
visited once and the recursion ends. Every table in it is filtered by tenant id, and the composite
foreign keys keep membership edges inside a tenant.

`groupsOf(user)` is the `g:` and `s:` part of the same set.

**Why every active user gets `t:<tenant>:all`.** The tenant principal means "everyone in the
tenant", and only appears on documents a source really shared that widely: discoverable Drive
sharing to a tenant domain or the public web, Jira "anyone" grants, Jira application roles only
when `applicationRoleAccess: tenant` is set, Kayzen's "company" documents, the public handbook.
Uncertain permissions never become `t:…:all`; they're quarantined (empty ACL).

## Document ACLs

`document.acl` is a sorted, de-duplicated JSON array of principals, written by connectors through
`Documents.upsert` (which normalizes and rejects other tenants' principals).

- **OR semantics**: a user may read the document if *any* of their principals is in the ACL.
  There are no deny entries and no roles in the ACL.
- **AND rules are resolved at sync time**: Confluence space access *and* page restrictions, Jira
  project access *and* security level. The connector expands groups and intersects, so the stored
  list is already the narrower set. Anything it can't expand drops out (narrower, never wider).
- **Empty ACL** = nobody. **Quarantined** (`permission_state = incomplete`) = nobody, enforced by a
  check constraint that its ACL is empty.
- **Atomic updates**: an ACL and its state are written in one `UPDATE`, so there's never a moment
  with a half-applied ACL. Content updates go forward by version; ACL updates by observation time.
- **Deleted** documents keep a tombstone (`deleted_at`) and are never visible.

## Early filter: `visibleDocuments(user, titleFilter)`

`DocumentAccess.visibleDocuments`. The stand-in for search until M4.

```sql
SELECT ... FROM document
WHERE tenant_id = :tenant AND deleted_at IS NULL AND permission_state = 'complete'
  AND acl ?| :principals                 -- any of the user's principals
  AND (:title IS NULL OR title ILIKE :title ESCAPE '\')
ORDER BY title, id LIMIT :limit
```

The ACL test runs in PostgreSQL. `?|` is "does this JSON array contain any of these strings",
served by the partial GIN index `document_acl_visible_idx` (default `jsonb_ops`; the earlier
`jsonb_path_ops` index couldn't answer `?|`). Results carry metadata only: id, source, title, URL,
type, timestamps. Nothing returns all documents for Java to filter.

## Late check: `canRead(user, doc)`

`DocumentAccess.canRead` re-checks everything independently, right before content would be used:

1. principals (active user, active tenant)
2. the document exists **in the user's tenant** (queried with the tenant id; an id that exists in
   another tenant is reported as `TENANT_MISMATCH`, logged and audited)
3. not deleted, permissions complete, every ACL entry valid and in this tenant
4. one of the user's principals is in the ACL
5. **freshness**: the permissions were confirmed within `max-staleness` (10 minutes)
6. if not fresh: ask the source (below). Only if the stored ACL *and* the source's current
   ACL both allow, access is granted. A source answer can narrow access, never widen it.

Every outcome is an `AccessDecision` with a reason (`GRANTED`, `NOT_IN_ACL`, `REVOKED_AT_SOURCE`,
`SOURCE_TIMEOUT`, ...). Any exception is `ERROR`, which denies.

### Freshness

A document's permissions are "confirmed as of" the later of:

- `document.acl_observed_at`: when a sync (or a source check) last read this document's ACL;
- `sync_cursor.permissions_synced_at`: when its connector last completed a run that would have
  seen *any* permission change. Set at the start time of a successful reconcile, or of a
  successful incremental run for sources whose change feed reports permission changes:

| Source | Incremental run confirms permissions? |
|--------|---------------------------------------|
| Slack | yes: a document's ACL is only its channel (`s:…:slack:<channel>`), and the channel's members (which include the `workspace` group while the channel is public) are re-read every run, so privacy changes and membership changes are both membership changes |
| Kayzen, GitLab handbook | yes: the whole dataset is compared every run |
| Google Drive | **no**: changes to inherited sharing (a parent folder, shared-drive membership) aren't guaranteed to appear per file in the change feed; only files the run re-read, and a reconcile, are confirmed |
| Confluence | no: restriction changes don't change the page version; only reconcile (30 min) or webhooks |
| Jira | no: permission scheme changes don't touch issues; only reconcile (30 min) |

A run vouches for permissions only if it **succeeded and rejected no document** (a rejected
document keeps its old ACL), and only as of the time the pass **first started** (a reconcile
resumed after a failure doesn't move the date forward). With default intervals, Slack/Kayzen stay
fresh while their syncs succeed; Drive, Confluence and Jira documents not re-read recently are
checked at the source on read.

Applying ACLs: content goes forward by version, ACLs by observation time, with one exception: an
ACL that grants a subset of the stored one is always applied, even if read earlier (it can only
deny too much until the next read).

### Asking the source

`SourcePermissionCheck` (interface in `documents`, implemented by `connectors`) asks the
document's connector for that one document's current permissions, on a virtual thread, with a
**200 ms** timeout (`source-check-timeout`), **1.5 s** for Confluence and Jira (`source-check-timeouts`, they need
several calls). A check that misses its timeout is denied for this request but keeps running in the background (up to
`source-check-background-limit`, 10 s) and stores the source's answer, so the next request finds fresh permissions.
A result page is checked in parallel (`DocumentAccess.canReadAll`). At most 32 checks run at once; more are denied,
not queued.

| Connector | What it calls | Notes |
|-----------|---------------|-------|
| Google Drive | `files.get` (exists, trashed, in scope) + `permissions.list` | 2+ requests |
| Confluence | page + ancestors + space permissions + restrictions, same code as sync | several requests: often slower than 200 ms → denied |
| Jira | issue + permission scheme + security level, same code as sync | several requests |
| Slack | `conversations.info` (bot still in channel, privacy) + thread exists | channel *membership* comes from the last sync |
| Kayzen, handbook | not supported | stale → `STALE_UNVERIFIABLE` (denied) |

Outcomes: current ACL → stored (a `PERMISSIONS` change event if different) and used for the
decision; gone → tombstoned; incomplete → quarantined; timeout, error, disabled or unauthorized
connector → denied. **These calls have only been exercised against fake APIs**; no live account
was available (see the tracker).

## Principal cache (Redis)

`PrincipalCache` stores each user's principal set for 5 minutes (`cache-ttl`):

```
teambrain:permissions:principals:<tenant id>:<user id>   JSON set, TTL 5 min
teambrain:permissions:gen:<tenant id>:<user id>          generation, bumped on invalidation
teambrain:permissions:tgen:<tenant id>                   tenant generation
```

An entry is used only if its tenant id and user id match the request, it's younger than the TTL,
and both generations match the current ones. Generation keys never expire, so a lost counter
can't make an old entry valid again (the local Redis is also `noeviction`). Generations are read *before* computing, so an
invalidation that lands while a set is being computed makes the written entry unusable (no
stale write-back race). Only active users' sets are cached. ACLs are never cached, so a changed
or deleted document is reflected on the very next query.

**Redis down**: lookups and writes fail fast (200 ms command timeout), the cache is skipped for
5 s, and principals are computed from PostgreSQL every time. A Redis error never grants anything;
if PostgreSQL is also down, `principalsOf` throws and every check denies.

## Cache invalidation

The `identity` module publishes an `AccessChange` event in the same transaction as every change
that can alter someone's principals. Right after commit, `AccessChangeListener` deletes the
affected entries and bumps their generation (or the tenant generation):

| Event | Published when | Invalidates |
|-------|----------------|-------------|
| `UserLinked` / `UserUnlinked` | a source account gets / loses its mapping (automatic or admin) | that user |
| `UserStatusChanged` | `PUT /admin/users/{id}/status` | that user |
| `SourceAccountChanged` | a mapped source account is deactivated / reactivated | that user |
| `MembershipChanged` | a source group's members changed (users computed: added/removed members and everyone under added/removed groups), or a source identity sweep | those users |
| `MembershipChanged(wholeTenant)` | TeamBrain identity import (which also re-applies source account mappings) | the whole tenant |
| `TenantStatusChanged` | `PUT /admin/tenants/{slug}/status` | the whole tenant |

Changes made directly in the database (e.g. `UPDATE tenant SET status = …`) publish nothing:
cached sets live on until the TTL (5 min) or `DELETE /admin/permissions/users/{id}/cache`.

Invalidation is idempotent and order-independent (deletes, and generations that only go up). If
Redis is unreachable, the invalidation is queued and retried every 5 s, and this instance ignores
cached entries for that tenant until the TTL has passed. Another instance could serve an entry
written before the change for at most the TTL (5 min) if Redis came back before the retry. The
same events go to the audit log.

`DocumentChanged` (`PERMISSIONS`, `DELETED`) needs no cache invalidation: ACLs aren't cached.

## Revocation: how fast access goes away

| What changed | Effective for TeamBrain |
|--------------|-------------------------|
| Document ACL narrowed or document deleted, as stored | immediately (next query) |
| …at the source | when the connector syncs it (Drive/Slack: ≤ ~3 min by polling; Jira/Confluence: webhooks in seconds, else reconcile) or when a read finds it stale and asks the source |
| User disabled, unlinked, removed from a group | immediately after commit (cache invalidated); at worst the cache TTL (5 min) |
| Source group membership | at the connector's next sync, then immediately |

Measured numbers: [results](../results.md#permissions-can-a-user-ever-see-a-document-they-shouldnt).

## Known limitations

- **Membership freshness**: the late check re-reads a document's ACL at the source, but group
  memberships come from the last sync. Someone removed from a group at the source keeps that
  group's access until the connector's next sync (Slack/Confluence/Jira: every incremental run;
  Drive: only with `syncGroupMembers`, every 30 minutes and on reconcile; without it Drive groups grant nobody).
- **Cross-instance cache**: if Redis is unreachable during an invalidation and comes back before the
  retry, other instances may serve a set up to the TTL (5 min) old.
- **Admins are global**: `teambrain-admin` can inspect and change every tenant (as ADR 0003).
- **`t:<tenant>:all`** goes to every active TeamBrain user, including users without an account at
  that source; it's only written for content the source shared with everyone in the organisation.
- **`chunk.acl`** isn't written yet; M4 must keep it equal to the document ACL (including refreshes
  by the late check).

## Audit and logs

- `audit_event` (module `audit`): identity linked/unlinked (with method or reason), user status,
  account status, membership changes (counts), cross-tenant attempts, revocations and deletions
  found at the source, failed source checks, admin cache drops and refreshes. Ids and reasons only.
- Logger `teambrain.security`: one line per denial (`reason`, tenant id, user id, document id),
  grants at DEBUG, cross-tenant attempts and source failures at WARN. Never titles, content,
  emails, tokens or payloads.

## Metrics

| Metric | Tags |
|--------|------|
| `teambrain.permissions.principals` (timer) | `cache` = hit / miss / bypass |
| `teambrain.permissions.cache` (counter) | `result` = hit / miss / bypass / error |
| `teambrain.permissions.cache.invalidations` | `scope` = user / tenant, `result` = ok / failed |
| `teambrain.permissions.decisions` | `outcome` = granted / denied, `reason` |
| `teambrain.permissions.visibility` | `result` = ok / inactive_user / error |
| `teambrain.permissions.stale` | – |
| `teambrain.permissions.source_checks` (timer) | `result` = current / gone / unsupported / unavailable / timeout |

No user, document or tenant ids as tags.

## Module boundaries

- `permissions`: principals, ACL model, `AccessPrincipals`, the cache, `AccessPolicy` (the rules as
  pure functions), `AccessDecision`, `PermissionsProperties`. Depends on `identity`.
- `identity`: users, groups, source identities, the recursive membership query, `AccessChange` events.
- `documents`: `DocumentAccess` (the only read API for documents; it applies `AccessPolicy`) and the
  `SourcePermissionCheck` interface. `Documents` has write methods only.
- `connectors`: implements `SourcePermissionCheck`.
- `audit`: records `AccessChange` and `SecurityEvent`.
- `admin`: debugging endpoints, all behind `teambrain-admin`.

M4 search must take candidate documents from `visibleDocuments` (or an equivalent filtered query
using `principalsOf`) and call `canRead` before returning content or passing it to a model.
