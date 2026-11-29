# Runbook: Permissions troubleshooting

Everything below uses the admin API (`TOKEN=$(make -s admin-token)`) and SQL
(`docker compose -f infra/docker-compose.yml exec postgres psql -U teambrain -d teambrain`).

```sh
A="Authorization: Bearer $TOKEN"; API=localhost:8080/api/v1/admin
curl -s -H "$A" "$API/permissions/users/<user id>?tenant=kayzen" | jq                 # principals + cache state
curl -s -H "$A" "$API/permissions/users/<user id>/documents?tenant=kayzen&title=x" | jq   # what they can see
curl -s -H "$A" "$API/permissions/users/<user id>/documents/<doc id>?tenant=kayzen" | jq  # decision + reason
curl -s -H "$A" "$API/permissions/documents/<doc id>?tenant=kayzen" | jq                # ACL, state, freshness
curl -s -X POST -H "$A" "$API/permissions/documents/<doc id>/refresh?tenant=kayzen" | jq   # ask the source now
curl -s -H "$A" "$API/permissions/groups/<group key>/members?tenant=kayzen" | jq        # effective members
curl -s -H "$A" "$API/permissions/status?tenant=kayzen" | jq                           # per-connector freshness
curl -s -X DELETE -H "$A" "$API/permissions/users/<user id>/cache?tenant=kayzen"        # drop cached principals
curl -s -H "$A" "$API/audit?tenant=kayzen&limit=50" | jq
```

Find a user id: `SELECT id, email, status FROM app_user WHERE email = '...';`

## User sees no documents

1. `GET …/permissions/users/<id>`: `status` must be `ACTIVE`. `UNKNOWN_USER` usually means the wrong
   tenant; `USER_DISABLED` → `PUT /api/v1/admin/users/<id>/status?tenant=<slug> {"status":"active"}` if intended.
2. `principals` should include their groups and `i:` accounts. No `i:` for a source → the account
   isn't mapped: `GET /api/v1/admin/identities?tenant=kayzen&unmapped=true`, then map it by hand
   (only after confirming it's the same person).
3. Documents may be quarantined: `SELECT count(*) FROM document WHERE permission_state='incomplete'`.

## User incorrectly sees a document

1. `GET …/permissions/documents/<doc>`: which ACL entry matches their `principals`?
2. A `g:`/`s:` entry: check membership (`…/groups/<key>/members`, or `source_membership`). Nested
   groups count: a member of a subgroup is a member.
3. A `t:…:all` entry: the source shared it tenant-wide (see the connector guide for when that
   happens). If that's wrong, fix sharing at the source and refresh.
4. An `i:` entry: check which account is mapped to them (`source_identity.user_id`), and how
   (`mapping_method`). A wrong automatic mapping → map by hand / unlink.
5. If it's a leak in TeamBrain's logic, add the case to the leak suite.

## Nested groups missing

`principals` lacks a parent group: check the edge exists, in the same tenant:
`SELECT * FROM group_member WHERE member_group_id = (SELECT id FROM user_group WHERE tenant_id=… AND group_key='child');`
or `parent_group_id`. Source groups pass only through `active` groups.

## Cache appears stale

`cache.computedAt` in `GET …/permissions/users/<id>` shows when the set was computed. Drop it with
`DELETE …/cache`. If that's needed often, an identity change path isn't publishing `AccessChange`
(bug); the cache TTL (5 min) bounds the damage. Check `teambrain.permissions.cache.invalidations`
for `result=failed`.

## Access remains after revocation

1. Was the change synced? `GET …/permissions/documents/<doc>` → `acl`, `aclObservedAt`,
   `connectorPermissionsSyncedAt`. If the ACL still has the user, the connector hasn't seen the
   change: run `POST /api/v1/admin/connectors/<id>/sync` (Drive/Slack) or `/reconcile`
   (Confluence/Jira), or `POST …/permissions/documents/<doc>/refresh`.
2. Membership revocations: check the source group's members in `source_membership`.
3. Expected bounds: [architecture/permissions.md](../architecture/permissions.md#revocation-how-fast-access-goes-away).

## Identity mapping missing

Accounts map only by verified email equal to exactly one user (case-insensitive, no aliases) or
`app_user.attributes.source_ids.<source>`. Atlassian often hides emails. Map by hand:
`PUT /api/v1/admin/identities/<identity id>/mapping {"userId": "..."}` (locks it).

## Connector permission sync failed

`GET …/permissions/status`: `stale: true` and old `permissionsSyncedAt` → the connector's syncs are
failing (`GET /api/v1/admin/connectors/<id>` → `sync.lastError`, `authState`). While stale, reads ask
the source; if that fails too, reads are denied (`SOURCE_UNAVAILABLE`). Fix the connector; access
returns after the next successful sync.

## Tenant mismatch

`TENANT_MISMATCH` in a decision, or `access.cross_tenant_denied` in the audit log: a caller passed
a document id from another tenant. Expected to be rare; repeated ones from one user are worth a
look (`SELECT * FROM audit_event WHERE action='access.cross_tenant_denied'`).

## Suspending a tenant

`curl -X PUT -H "$A" -H 'Content-Type: application/json' -d '{"status":"suspended"}' "$API/tenants/kayzen/status"`
denies every user of the tenant at once (cache invalidated, audited). Don't do it with SQL: that
skips the invalidation, and cached access lasts up to 5 minutes.

## Redis unavailable

Reads keep working (principals computed from PostgreSQL), a bit slower;
`teambrain.permissions.cache{result=error|bypass}` rises; the log says "Principal cache
unavailable". Failed invalidations are retried every 5 s once Redis is back. Nothing to do for
correctness; restore Redis for latency: `make infra-check`.

## Source permission refresh timeout

`SOURCE_TIMEOUT` decisions and `teambrain.permissions.source_checks{result=timeout}`: the source
took longer than 200 ms. Common for Confluence/Jira (several API calls per check). Options: keep
those documents fresh with webhooks / a shorter reconcile interval; raise
`teambrain.permissions.source-check-timeout` (trades latency for availability; never security).
