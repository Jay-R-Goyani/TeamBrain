# Identities and permissions

How TeamBrain records who may read each document, and who those people are. How reads are
checked against this (principal sets, early filter, late check, cache):
[permissions.md](permissions.md).

## Principals

Every document has an ACL: a set of principals. Anyone matching one can read it; empty = nobody.

| Principal | Meaning | Resolved through |
|-----------|---------|------------------|
| `t:<tenant>:all` | everyone in the tenant | – |
| `g:<tenant>:<group key>` | a TeamBrain group (and its subgroups) | `user_group`, `group_member` |
| `u:<tenant>:<email>` | a TeamBrain user | `app_user` |
| `i:<tenant>:<source>:<id>` | an account at a source (Slack user, Atlassian account, Google account) | `source_identity` → `app_user` |
| `s:<tenant>:<source>:<id>` | a group at a source (Google group, Confluence/Jira group, Slack channel members, Slack workspace) | `source_membership` (nested) → `source_identity` |

Source principals keep the source's own ids, so remapping an account to a different TeamBrain
user, or a membership change, never rewrites documents.

## Source identities

`source_identity` has one row per (tenant, source, kind, source id): email, whether the source
vouches for it, display name, status (`active`, `inactive`, `deleted`), the TeamBrain user it maps
to, how it was mapped, and whether an admin locked that mapping. `source_membership` holds the
member list of each source group (users or nested groups); every sync replaces a group's list, so
removals propagate.

Where identities come from:

| Source | Users | Groups and members |
|--------|-------|--------------------|
| Google Drive | accounts named in sharing | groups named in sharing, members **not** listed |
| Confluence | group members and restriction users | all groups + members |
| Jira | holders, actors, reporters, assignees, group members | groups referenced by grants + members |
| Slack | all workspace users | each joined channel's members (+ the `workspace` group while the channel is public); `workspace` = active non-guest humans |

## Mapping to TeamBrain users

In order, never by display name:

1. **Manual** (admin, locked): `PUT /api/v1/admin/identities/{id}/mapping {"userId": …}`. Automatic
   mapping never changes it. `null` unlinks and keeps it unlinked. `DELETE …/mapping/lock` hands it
   back to automatic mapping.
2. **Exact source id**: an `app_user` whose `attributes.source_ids.<source>` equals the id (for
   identity systems that know the source ids).
3. **Verified email**: the source vouches for the email (Google, Slack; Atlassian only for real
   `atlassian` accounts, not service-desk `customer` or `app` accounts) and exactly one user in the
   tenant has it, **and no other account of the same source carries the same verified email**. If two
   do, neither is mapped automatically (whatever order they arrive in); an admin decides.

Safeguards:

- one account per source per user (unique index); two accounts with the same verified email both
  stay unmapped and show up in `GET /api/v1/admin/identities?tenant=…&unmapped=true`;
- an identity import re-applies the rules to every unlocked account (a changed email moves or drops
  the mapping);
- if an automatically mapped email changes or stops matching, the mapping is removed;
- tenants are separate: an identity can only map to a user in its own tenant (FK);
- deactivated accounts keep their mapping but are `inactive` and don't count as group members;
- identities missing from a complete reconcile pass become `deleted` and lose their memberships.

## Fail closed

| Situation | Result |
|-----------|--------|
| Permissions can't be read (403/404 on the permissions API) | document stored **quarantined**: `permission_state = incomplete`, ACL `[]` |
| Unknown permission type / holder | quarantined |
| A group whose members can't be read | grants nobody |
| Can be named but not expanded (Slack-style link sharing, Jira application role, Confluence space role) | kept as an `s:` principal that resolves to nobody |
| Several rules must all hold (Confluence restrictions, Jira security levels) | groups expanded and intersected; anything unexpandable drops out, so the result is only ever narrower; reason in `metadata.permissionNote` |

Quarantine is enforced three times: connectors return an empty ACL, `DocumentWrite` forces it, and a
database constraint rejects an incomplete document with a non-empty ACL. A later sync that can read
the permissions releases it (a `PERMISSIONS` change).

Nothing is ever made tenant-wide by default. Tenant-wide happens only for: discoverable Drive
sharing to a domain listed in `tenantDomains` or to the public web; Jira "anyone" grants; Jira
application roles when `applicationRoleAccess: tenant`; the synthetic Kayzen "company" ACL; the public
GitLab handbook.

## Permission changes

A document's content only moves forward by version. Its ACL moves forward by **observation time**:
a newer read of the permissions replaces the stored ACL even when the version is unchanged
(Confluence restriction edits, Jira scheme changes, Drive sharing changes). Such a change publishes
`DocumentChanged` with `change = PERMISSIONS`.

| Change at the source | Picked up by |
|----------------------|--------------|
| Drive sharing granted/revoked | Changes API (next sync) |
| Confluence restriction / space permission | webhook, or reconcile |
| Jira security level | next sync; permission scheme / role → reconcile |
| Slack channel join/leave, user deactivated | next sync (membership, not documents) |
| Group membership (Confluence, Jira) | next sync for un-intersected ACLs; intersected ACLs at the next re-read of the item (reconcile) |
