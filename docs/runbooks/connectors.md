# Runbook: Connectors

Operating the real connectors locally. Setup per source: [docs/connectors](../connectors/README.md).

## Status at a glance

```sh
make connectors-check                 # PASS/FAIL per connector of the running app
TOKEN=$(make -s admin-token)
curl -s -H "Authorization: Bearer $TOKEN" 'localhost:8080/api/v1/admin/connectors?tenant=kayzen' | jq
curl -s -H "Authorization: Bearer $TOKEN" localhost:8080/api/v1/admin/connectors/<id>/runs | jq
```

Per connector: `authState`, `missingSecrets`, `sync.status`, `sync.lastError`,
`sync.consecutiveFailures`, `sync.lastRun` (pages, created, updated, permissionsUpdated, deleted,
unchanged, stale, rejected, quarantined, identities, retries, rateLimited), `documents` (live,
deleted, quarantined), `lastReconcileAt`.

Micrometer metrics (expose with `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,metrics` locally):
`teambrain.connector.sync` (timer; type, mode, status), `teambrain.connector.documents` (type, outcome),
`teambrain.connector.retries`, `teambrain.connector.rate_limited`, `teambrain.connector.webhooks`
(type, status).

## Schedules

| | Incremental | Reconcile |
|-|-------------|-----------|
| gdrive | 2 min | 24 h |
| confluence | 2 min | 30 min |
| jira | 2 min | 30 min |
| slack | 2 min | 6 h |
| kayzen, gitlab-handbook | 5 min | – |

Per connector: `PATCH …/<id>` with `syncIntervalSeconds` (≥ 60) / `reconcileIntervalSeconds`
(≥ 300). The scheduler ticks every minute; a connector with pending webhook events runs on the
next tick regardless of its interval. One sync per connector at a time across all instances
(advisory lock).

## Credentials

- Set or replace: `PUT …/<id>/secrets` with `{"name": "value"}` (write-only; names only in responses).
- OAuth: `POST …/<id>/authorize`, open the URL. Tokens are refreshed automatically; Atlassian's
  rotating refresh tokens are replaced on every refresh.
- `authState: reauthorization_required`: the grant was revoked or a refresh failed. Authorize again;
  the next sync resumes from the saved cursor.
- Rotation of the encryption key (`TEAMBRAIN_SECRETS_KEY`) isn't automated: re-enter secrets after
  changing it (decryption names the key id that's missing).

## Webhooks locally

The app binds to 127.0.0.1. To receive real webhooks, run a tunnel to port 8080 (e.g.
`cloudflared tunnel --url http://localhost:8080`) and register
`https://<tunnel>/api/v1/webhooks/<connector id>` at the source. Admin endpoints remain protected
by Keycloak tokens; webhooks are verified by signature (Slack signing secret; `webhookSecret` for
Jira/Confluence). Accepted events are stored in `webhook_event` (type + ids only) and trigger a sync.

```sql
SELECT event_type, hints, received_at, processed_at FROM webhook_event ORDER BY received_at DESC LIMIT 20;
```

## Quarantined documents

```sql
SELECT source, external_id, title, permission_note FROM document
WHERE permission_state = 'incomplete' AND deleted_at IS NULL;
```

Fix the account's access at the source (or the scopes), then `POST …/<id>/reconcile`.

## Identities

```sh
curl -s -H "Authorization: Bearer $TOKEN" 'localhost:8080/api/v1/admin/identities?tenant=kayzen&unmapped=true' | jq
curl -s -X PUT -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"userId":"<app_user id>"}' localhost:8080/api/v1/admin/identities/<identity id>/mapping
```

## Removing a connector

`DELETE …/<id>` tombstones all its documents (DELETED events go out), then removes the connector,
its secrets, cursor, runs and webhook events.

## Troubleshooting

| Symptom | Look at | Fix |
|---------|---------|-----|
| 401 on admin API | token | `make admin-token`; tokens last 5 minutes |
| 403 on admin API | role | the token must carry realm role `teambrain-admin` (`make seed` sets up `teambrain-admin-cli`) |
| `connector isn't authorized` (409) | `authState` | finish `/authorize` |
| `a sync is already running` (409) | `sync.status` | wait; the lock is per connector |
| failures with `rateLimited` > 0 | runs | normal; persistent → raise the interval |
| sync `failed`, `lastError` mentions a scope | source app config | add the scope, reauthorize |
| webhook 401 | secret / clock | match the secret; keep the clock in sync (Slack 5 min window) |
| deletions slow | `lastReconcileAt` | configure webhooks or lower `reconcileIntervalSeconds` |
