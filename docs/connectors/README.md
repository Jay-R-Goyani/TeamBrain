# Connectors

| Connector | Type | Auth | Change detection | Guide |
|-----------|------|------|------------------|-------|
| Google Drive | `gdrive` | OAuth 2.0 (Google) | Changes API every 2 min; daily reconcile | [google-drive.md](google-drive.md) |
| Confluence Cloud | `confluence` | API token or OAuth 2.0 (3LO) | CQL every 2 min; webhooks; reconcile every 30 min | [confluence.md](confluence.md) |
| Jira Cloud | `jira` | API token or OAuth 2.0 (3LO) | JQL every 2 min; webhooks; reconcile every 30 min | [jira.md](jira.md) |
| Slack | `slack` | OAuth 2.0 bot install, or bot token | history every 2 min; Events API; reconcile every 6 h | [slack.md](slack.md) |
| Kayzen Technology (synthetic) | `kayzen` | none | dataset fingerprint | [../architecture/connectors.md](../architecture/connectors.md#kayzen-connector-type-kayzen) |
| GitLab handbook | `gitlab-handbook` | none (local clone) | git diff | [../architecture/connectors.md](../architecture/connectors.md#gitlab-handbook-connector-type-gitlab-handbook) |

How they work underneath: [connector framework](../architecture/connectors.md),
[identities and permissions](../architecture/identity-and-permissions.md). Day-to-day operations
and troubleshooting: [connector runbook](../runbooks/connectors.md).

## Common workflow

Everything goes through the admin API, which needs a Keycloak token with the `teambrain-admin`
role. Locally:

```sh
make up && make seed            # stack + Kayzen users; seed also creates the admin API client
make app-run                    # in another terminal
TOKEN=$(make -s admin-token)
API=http://127.0.0.1:8080/api/v1/admin/connectors
AUTH="Authorization: Bearer $TOKEN"
```

1. **Register**: `curl -H "$AUTH" -H 'Content-Type: application/json' -d @connector.json $API`
   (credentials go in `secrets`, never in `config`; responses only ever show secret *names*).
2. **Authorize** (OAuth types): `curl -X POST -H "$AUTH" $API/<id>/authorize` returns a URL; open it,
   consent, and the provider redirects to `/api/v1/oauth/callback`, which stores the tokens.
3. **Test**: `curl -X POST -H "$AUTH" $API/<id>/test`.
4. **Sync**: `curl -X POST -H "$AUTH" $API/<id>/sync` (or wait for the scheduler);
   full pass: `curl -X POST -H "$AUTH" $API/<id>/reconcile`.
5. **Watch**: `curl -H "$AUTH" $API/<id>` (status, counts, auth state, missing secrets),
   `curl -H "$AUTH" $API/<id>/runs`, and `make connectors-check`.

## Live tests

`make test-live-connectors` runs read-only tests against real accounts. Each test is skipped (and
says which variables are missing) unless configured:

| Test | Variables |
|------|-----------|
| Google Drive | `TB_LIVE_GDRIVE_CLIENT_ID`, `TB_LIVE_GDRIVE_CLIENT_SECRET`, `TB_LIVE_GDRIVE_REFRESH_TOKEN` |
| Confluence | `TB_LIVE_CONFLUENCE_SITE`, `TB_LIVE_CONFLUENCE_EMAIL`, `TB_LIVE_CONFLUENCE_TOKEN`, optional `TB_LIVE_CONFLUENCE_SPACES` |
| Jira | `TB_LIVE_JIRA_SITE`, `TB_LIVE_JIRA_EMAIL`, `TB_LIVE_JIRA_TOKEN`, optional `TB_LIVE_JIRA_PROJECTS` |
| Slack | `TB_LIVE_SLACK_BOT_TOKEN` |

Never commit these values. CI never runs live tests.

## Several connectors of one type

A workspace may connect, say, two Jira sites. The first connector of a type keeps the type as its source key
(`jira`); later ones get `<type>.<name>` (`jira.eu`, from the connector's name). Documents, principals and deletion
sweeps are per source key, so the two never mix, even when their ids collide.
