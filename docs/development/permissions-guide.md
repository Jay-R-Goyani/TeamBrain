# Developer guide: permissions

For anyone writing code that shows documents to users. The design and the reasons behind it:
[architecture/permissions.md](../architecture/permissions.md).

## The API you use

```java
// who is asking: always tenant + user
var user = new UserRef(tenantId, userId);

// candidates: permission-filtered in SQL, metadata only
List<VisibleDocument> docs = documentAccess.visibleDocuments(user, "travel policy");

// right before using one: the late check (may ask the source)
AccessDecision d = documentAccess.canRead(user, doc.id());
if (!d.allowed()) {
    // skip it; d.reason() says why (for logs/metrics, not for the end user)
}
```

- Never query the `document` table from another module. `documents.internal` is closed to other
  modules (Spring Modulith verifies it) and `Documents` only has write methods.
- Never call `canRead` and then show something else, or cache its answer across requests.
- If you need the principal set itself (e.g. to filter chunks in M4), use
  `AccessPrincipals.principalsOf(user)` and match it the same way: `acl ?| principals`, with the
  tenant id in the `WHERE` clause. Then still call `canRead` on what you return.
- An exception anywhere means "deny". Don't catch and continue with partial results.

## How `principalsOf` works

`AccessPrincipals.principalsOf` → `PrincipalCache.lookup` (Redis) → on a miss
`AccessPrincipals.compute` → `Users.access` (one SQL statement) → `EffectivePrincipals`.

The SQL (`identity/Users.java`) has two recursive parts:

```sql
groups(id) AS (
    SELECT group_id FROM group_member WHERE tenant_id = :t AND member_user_id = :u   -- direct
    UNION                                                                           -- not UNION ALL
    SELECT e.parent FROM edges e JOIN groups g ON e.child = g.id)                   -- one level up
```

`edges` holds both kinds of "child counts as member of parent": `group_member.member_group_id` and
`user_group.parent_group_id`. PostgreSQL runs the recursive part until it produces no new rows;
`UNION` discards rows already produced, which is what stops `A ⊂ B ⊂ A` from looping forever.
Source groups work the same way from the user's active source accounts through
`source_membership`, only passing through groups whose status is `active`.

Example: Ravi is in `eng-payments`; `eng-payments` has parent `eng`; group `guild` contains
`eng-payments`. Ravi's groups: `eng-payments`, `eng`, `guild`.

## How ACL filtering works

`DocumentReads.visible` (`documents/internal`): `acl ??| CAST(:principals AS text[])`. `?|` is
PostgreSQL's "any of these keys/strings is in the JSON array"; it's written `??|` in Java because
JDBC treats a lone `?` as a parameter. The partial GIN index `document_acl_visible_idx` makes it an
index lookup.

## How `canRead` works

`DocumentAccess.decide`:

1. `principalsOf(user)`
2. `DocumentReads.permissions(tenantId, documentId)` (tenant in the `WHERE`)
3. `AccessPolicy.decide(principals, facts, now, maxStaleness)`: the rules as a pure function,
   unit-tested in `AccessPolicyTests`
4. if the answer is `STALE`: `checkAtSource` → `SourcePermissionCheck.check` on a virtual thread
   with a timeout → store the answer (`Documents.applyCheckedPermissions` / `deleteChecked`) →
   `AccessPolicy.afterSourceCheck`

## How a connector supports the source check

Implement two methods on your `Connector`:

```java
@Override
public boolean checksPermissions() { return true; }

@Override
public SourcePermissions currentPermissions(String externalId, SyncContext ctx) throws ConnectorException {
    // read-only, fast; SourcePermissions.gone() if it no longer exists or isn't visible to the connector;
    // new SourcePermissions(true, Acl.nobody(), false, why) if the permissions can't be read
}
```

Reuse the same code the sync uses to build the ACL, so a check and a sync can never disagree. If
your change feed sees every permission change, also override
`ConnectorFactory.incrementalSyncTracksPermissions()` to return `true`.

## How cache invalidation works

When you change anything that affects who's in a group or which account maps to whom, publish an
`AccessChange` (`identity` module) **inside the transaction** that makes the change, naming the
affected users (or `wholeTenant`). `AccessChangeListener` invalidates after commit. Existing
publishers: `SourceIdentities` (mapping, account status, memberships, sweeps), `Users.setStatus`,
`IdentityImport`. If you add a new path that changes memberships and forget the event, the
property test (which changes memberships through production APIs and checks immediately) fails.

## How the oracle and property tests work

See [testing/security-testing.md](../testing/security-testing.md).
