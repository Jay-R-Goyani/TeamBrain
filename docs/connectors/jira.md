# Jira connector (`jira`)

Jira Cloud issues with project permissions and issue security levels.

## Requirements

A Jira Cloud site and an account that can browse the projects **and read permission schemes,
issue security level members and group members**. In practice that's a Jira administrator (or the
`manage:jira-configuration` OAuth scope). Without it, issues are quarantined rather than guessed.

## Authentication

API token (local development), same as [Confluence](confluence.md#authentication), or OAuth 2.0 (3LO)
with scopes `read:jira-work`, `read:jira-user`, `manage:jira-configuration`, `offline_access`.

```json
{
  "tenant": "kayzen", "type": "jira", "name": "Jira",
  "config": { "siteUrl": "https://kayzen.atlassian.net", "email": "sync-bot@kayzen.com", "projects": ["ENG", "OPS"] },
  "secrets": { "apiToken": "<token>", "webhookSecret": "<random string>" }
}
```

| Config | Default | |
|--------|---------|-|
| `siteUrl`, `authMode`, `email`, `clientId` | | as Confluence |
| `projects` | all visible | project keys |
| `includeComments` | true | comments without visibility restrictions are included |
| `applicationRoleAccess` | `none` | `tenant` = treat "any licensed Jira user" grants as everyone in the tenant |
| `pageSize` | 50 | |

## What is synced

| Jira | TeamBrain |
|------|-----------|
| issue id (stable across key changes) | `external_id` |
| `updated` (ms) | `source_version` |
| key + summary, `/browse/<key>` | title, url |
| summary, status, type, description (ADF → text), public comments | content |
| key, project, status, type, labels, reporter, assignee, created, security level | metadata |

Comments restricted to a role or group are left out (`metadata.restrictedCommentsOmitted`).

## Permissions

Readers = holders of **BROWSE_PROJECTS** in the project's permission scheme, and, if the issue has a
**security level**, also the level's members (intersection; groups expanded from Jira).

| Holder | Principal |
|--------|-----------|
| user | `i:<tenant>:jira:<accountId>` |
| group | `s:<tenant>:jira:<groupId>` |
| project role | its actors (users and groups) |
| reporter / assignee / project lead | that person (per issue) |
| anyone | `t:<tenant>:all` |
| application role (any licensed user) | `s:…:application-role:<role>` → nobody, unless `applicationRoleAccess: tenant` |
| other (custom fields, …) | issue quarantined |

Unreadable permission scheme or security level → the affected issues are quarantined.
Many default Jira schemes grant Browse to an application role; with the default setting those
issues are readable only by explicitly granted users/groups. Set `applicationRoleAccess: tenant`
when every TeamBrain user is a Jira user.

## Incremental sync, webhooks, reconcile

- Every run: webhook hints (re-read; 404/403 → deleted), then issues updated since the last run
  (enhanced JQL `/rest/api/3/search/jql` with `nextPageToken`; one-day look-back, seen issues skipped).
- Security-level changes update `updated`, so they arrive incrementally. Permission scheme or
  role changes don't: they're picked up by reconcile.
- **Webhooks:** Jira admin webhook to `https://<public-host>/api/v1/webhooks/<connector id>` for
  issue created/updated/deleted with the `webhookSecret`; verified with `X-Hub-Signature`.
- **Reconcile** (30 min): all issues; deleted or no-longer-visible issues are swept.

Deletion latency: seconds with webhooks, up to 30 min without.

## Limitations

- Attachments, worklogs and history aren't synced.
- Per-comment visibility isn't modelled; restricted comments are omitted.
- Atlassian often hides emails, limiting automatic identity mapping.

## Troubleshooting

| Symptom | Fix |
|---------|-----|
| everything quarantined | the account can't read permission schemes: use a Jira admin / add `manage:jira-configuration` |
| ACLs contain `application-role:any` only | the scheme grants Browse to all licensed users; consider `applicationRoleAccess: tenant` |
| `rateLimited` in runs | Jira Cloud rate limits; the engine honours Retry-After |

## Creating issues (live actions)

With `TEAMBRAIN_ACTION_MODE=live`, an approved "create Jira issue" proposal is created through this connection.
API-token connections act with the token owner's rights; OAuth connections need `"allowIssueCreation": true`, which
adds the `write:jira-work` scope (authorize again after setting it). With one configured `projects` entry, it's the
default project. Every created issue is labelled `teambrain` and `teambrain-<action id>`.
