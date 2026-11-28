# ADR 0003: Source permissions, identity mapping and admin API authentication

- **Status:** Accepted
- **Date:** 2026-11-28
- **Milestone:** M2

## Context

Drive, Confluence, Jira and Slack each have their own users, groups and permission rules, often
with "and" semantics (Confluence page restrictions stack; Jira security levels narrow project
access). Their accounts don't always expose emails. Getting this wrong means leaking content; being
too strict hides content from people who should see it. The admin API also needed real
authentication before it could take credentials and be reachable by webhooks.

## Decision

1. **Source principals.** ACLs reference source accounts and groups (`i:`/`s:` with the source's own
   ids). Identity mapping and group membership live in `source_identity`/`source_membership` and are
   resolved at read time.
2. **Intersections are expanded.** When a source requires several rules to hold, groups are expanded
   to users with the synced memberships and intersected. Unexpandable parts drop out.
3. **Fail closed, visibly.** Unreadable or unknown permissions quarantine the document (ACL `[]`,
   `permission_state = incomplete`), enforced in code and by a database constraint. Counts are shown
   in connector status.
4. **ACL by observation time.** A newer read of permissions wins even without a new version.
5. **Mapping by exact id or verified email only**, manual mapping locked, one account per source per user.
6. **Admin API behind Keycloak.** OAuth 2.0 resource server; `/api/v1/admin/**` needs the realm role
   `teambrain-admin`. Webhooks and the OAuth callback stay open but verify signatures/state.

## Alternatives considered

- Expanding every group into users at ingest: membership changes would rewrite documents and
  nested groups would go stale.
- Treating Jira application roles / Drive link sharing as tenant-wide: convenient, but grants access
  the source never gave. Made opt-in (`applicationRoleAccess`) or not at all.
- Dropping uncertain documents instead of quarantining: loses track of them and hides the problem.
- A shared admin API key: simpler, but no identity, no roles, and a second credential system.

## Consequences

- Some legitimate readers see less (e.g. Google group shares without directory sync, intersected ACLs
  with unreadable groups). Each case is recorded in `permission_note` / `metadata.permissionNote`.
- Intersected ACLs are user lists, refreshed when the item is re-read (reconcile), not on every
  membership change.
- Local development needs a Keycloak token for admin calls (`make admin-token`).
