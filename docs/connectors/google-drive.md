# Google Drive connector (`gdrive`)

Files and folders the authorizing account can see, with their sharing, kept up to date with the
Drive Changes API.

## Requirements

- A Google account (Workspace recommended; personal accounts work for testing).
- A Google Cloud project with the **Google Drive API** enabled.

## Google Cloud setup

1. Console → *APIs & Services* → *Library* → enable **Google Drive API**.
2. *OAuth consent screen*: user type *Internal* (Workspace) or *External* in testing mode with your
   account as a test user. Add the scope below.
3. *Credentials* → *Create credentials* → *OAuth client ID* → type **Web application**.
   Authorized redirect URI: `http://localhost:8080/api/v1/oauth/callback`
   (or whatever `TEAMBRAIN_OAUTH_REDIRECT_URI` is set to).
4. Note the client ID and client secret.

**Scope:** `https://www.googleapis.com/auth/drive.readonly`. It's the narrowest one that can both
download content and list permissions (`drive.metadata.readonly` can't download; `drive.file`
only sees files the app created). The authorize URL asks for `access_type=offline` and
`prompt=consent` so Google returns a refresh token.

## Register and authorize

```json
{
  "tenant": "kayzen",
  "type": "gdrive",
  "name": "Google Drive",
  "config": {
    "clientId": "1234-abc.apps.googleusercontent.com",
    "tenantDomains": ["kayzen.com"],
    "corpus": "user"
  },
  "secrets": { "clientSecret": "<from Google Cloud>" }
}
```

| Config | Default | |
|--------|---------|-|
| `clientId` | required | OAuth client |
| `corpus` | `user` | `user` = My Drive + shared with me; `drive` = one shared drive (`driveId` required) |
| `tenantDomains` | `[]` | Workspace domains that belong to this tenant (see permissions) |
| `maxFileBytes` | 10,000,000 | larger files are stored as metadata only |
| `pageSize` | 100 | |

Then `POST /api/v1/admin/connectors/<id>/authorize`, open the URL, consent. `authState` becomes
`authorized`. `POST …/test` shows the connected account.

## What is synced

| Drive | TeamBrain |
|-------|-----------|
| file id | `external_id` |
| `version` (grows on every server-side change) | `source_version` |
| name, `webViewLink`, `modifiedTime` | title, url, `source_updated_at` |
| mimeType, parents, owner, driveId, createdTime | metadata |
| folder | document with `doc_type = folder` (hierarchy via `metadata.parents`) |

Content: Google Docs and Slides are exported as text, Sheets as CSV; `text/*`, PDF, JSON, XML,
RTF and Office files are downloaded as-is (parsing happens in a later milestone). Anything else
(images, video, archives, Forms, Drawings) is stored as metadata only. `metadata.contentStatus`
says which: `exported`, `downloaded`, `unsupported_type`, `too_large`, `download_forbidden`.

## Permissions

From `permissions.list` for every file (files.get omits sharing for shared drives and for files
the account can't share):

| Drive permission | ACL principal |
|------------------|---------------|
| user | `i:<tenant>:gdrive:<account id>` |
| group | `s:<tenant>:gdrive:<group id>`, see limitation below |
| domain, discoverable, domain in `tenantDomains` | `t:<tenant>:all` |
| domain, link-only or another domain | `s:<tenant>:gdrive:domain:<domain>` (resolves to nobody) |
| anyone, discoverable (public on the web) | `t:<tenant>:all` |
| anyone with the link | `s:<tenant>:gdrive:anyone-with-link` (resolves to nobody) |
| expired or deleted permission | ignored |
| unknown type | document quarantined |

If Drive refuses `permissions.list` (403/404) the file is **quarantined**: stored with an empty
ACL and `permission_state = incomplete`, retried on every sync of that file.

Users are mapped to TeamBrain users by their Google account email (Google verifies it).

## Incremental sync, deletions, reconcile

- First run: take a changes start token, then list every file.
- Afterwards: `changes.list` from the saved token: content edits, sharing changes, trashing and
  removals all appear there. Trashed → deleted with the file's version; removed (deleted, or the
  account lost access) → deleted.
- If the token is rejected, the connector starts over with a full listing (logged).
- Reconcile (daily by default): full listing; files not seen are deleted.
- Every 2 minutes by default, so a deletion or revoked share on a file is reflected in ≤ ~3 minutes
  (interval + 1 min scheduler tick + sync time). Drive push notifications aren't used.
- Sharing inherited from a folder or a shared drive can change without a change entry for each
  file, so an incremental run only confirms the permissions of files it re-read. Other files count
  as stale 10 minutes after their last read or reconcile, and reads then ask Drive about that file
  (`files.get` + `permissions.list`, 200 ms budget; denied if slower or failing).

## Limitations

- **Group members aren't listed** (that needs the Admin SDK Directory API and admin consent), so
  a file shared only with a Google group is readable by nobody in TeamBrain until group
  membership sync is added. Fail-closed, but it hides content from legitimate readers.
- Link-only sharing is not treated as access.
- Only what the authorizing account can see is synced.
- One Drive connector per tenant.

## Troubleshooting

| Symptom | Fix |
|---------|-----|
| `authState: pending` | finish the authorize flow |
| `reauthorization_required` | the refresh token was revoked/expired (or the consent screen is in testing mode, where tokens expire after 7 days); authorize again |
| `redirect_uri_mismatch` at Google | add the exact callback URL to the OAuth client |
| many `quarantined` documents | the account can't see sharing of those files; use an account that can share them |
| `rateLimited` counts in runs | normal under load; runs back off and resume |
