# Confluence connector (`confluence`)

Pages of Confluence Cloud spaces, with space permissions and inherited page restrictions.

## Requirements

A Confluence Cloud site and an account that can **view** the spaces and their page restrictions,
and list groups and their members. Atlassian only shows restrictions and group members to users
allowed to see them; anything the account can't read leads to quarantined pages.

## Authentication

**API token (local development):** create a token at
<https://id.atlassian.com/manage-profile/security/api-tokens>.

```json
{
  "tenant": "kayzen", "type": "confluence", "name": "Confluence",
  "config": { "siteUrl": "https://kayzen.atlassian.net", "email": "sync-bot@kayzen.com", "spaces": ["ENG", "HR"] },
  "secrets": { "apiToken": "<token>", "webhookSecret": "<random string>" }
}
```

API tokens don't expire automatically but are tied to a person; prefer a dedicated account.

**OAuth 2.0 (3LO):** create an app at <https://developer.atlassian.com/console/myapps/>, add the
Confluence API with the scopes below, set the callback URL to
`http://localhost:8080/api/v1/oauth/callback`, then register with
`"config": {"authMode": "oauth", "clientId": "…", "siteUrl": "…"}` and secret `clientSecret`, and
run `/authorize`. The connector finds the site's cloud id itself. Refresh tokens rotate; the
newest one is always stored.

Scopes: `read:confluence-content.all`, `search:confluence`, `read:confluence-groups`,
`read:confluence-user`, `read:space:confluence`, `read:page:confluence`,
`read:content.metadata:confluence`, `offline_access`.

| Config | Default | |
|--------|---------|-|
| `siteUrl` | required | `https://<site>.atlassian.net` |
| `authMode` | `api_token` | or `oauth` |
| `email` | api_token only | account the token belongs to |
| `spaces` | all visible | space keys to include |
| `pageSize` | 50 | |

## What is synced

| Confluence | TeamBrain |
|------------|-----------|
| page id | `external_id` |
| version number | `source_version` |
| title, `/wiki` + webui link | title, url |
| body (storage format) | plain text content |
| spaceId, parentId, ancestors, authorId, createdAt | metadata (hierarchy) |
| trashed/archived page | deleted |
| groups + members | `source_identity` / `source_membership` |

## Permissions

A page is readable by people who can read the **space** *and* satisfy the read restriction of the
page *and of every ancestor* (Confluence inherits view restrictions).

- No restrictions: ACL = the space's read principals (`i:` users, `s:` groups; groups stay
  groups and are resolved when someone searches).
- With restrictions: the sets are intersected by expanding groups to users with the synced
  memberships, so the ACL lists `i:` users. Unexpandable groups drop out (narrower, never wider);
  the reason is in `metadata.permissionNote`.
- Space **role** principals can't be expanded through the API: named (`s:…:role:<id>`) but resolve
  to nobody.
- Confluence has no anonymous principal here, so Confluence content is never tenant-wide.
- If space permissions or a restriction can't be read: the page is quarantined.

Restriction edits don't change a page's version; they are picked up by webhooks
(`content_permissions_updated`) or the next reconcile, and stored as a `PERMISSIONS` change.

## Incremental sync, webhooks, reconcile

- Every run: webhook hints first (re-read those pages: gone → deleted), then groups + members,
  then pages changed since the last run (CQL `lastmodified`, with a one-day look-back because CQL
  dates are minute-precision in the user's time zone; already-seen pages are skipped).
- **Webhooks:** register a webhook to `https://<public-host>/api/v1/webhooks/<connector id>` for
  page created/updated/removed/trashed/restored and content permission events, with the same secret
  as `webhookSecret`. Requests are checked against `X-Hub-Signature` (HMAC-SHA256); unsigned or
  wrongly signed ones get 401. Only the page id is used; the page is re-read from Confluence.
  Locally the app listens on 127.0.0.1, so expose it with a tunnel (e.g. `cloudflared`) only for
  testing; the admin API stays protected by Keycloak auth.
- **Reconcile** (every 30 min by default): every page of every included space; deleted pages and
  permission drift are fixed.

Deletion/revocation latency: seconds with webhooks; up to the reconcile interval (30 min) without.

## Limitations

- Webhooks with a shared secret are available to Confluence admins (Data Center / system webhooks);
  without them deletions and restriction changes wait for reconcile.
- Blog posts, comments and attachments aren't synced yet.
- Emails are often hidden by Atlassian profile visibility, and only `atlassian` account types count
  as verified, so many accounts can't be mapped to TeamBrain users automatically; map them with `PUT /api/v1/admin/identities/{id}/mapping`.

## Troubleshooting

| Symptom | Fix |
|---------|-----|
| test fails with 401 | wrong email/token pair, or token revoked |
| pages quarantined | the account can't read space permissions or restrictions; grant it view access |
| restricted page shows an empty ACL | its readers are in groups whose members weren't readable; check `permissionNote` |
| webhook returns 403 | set the `webhookSecret` secret |
