# Connecting your own company

How to go from the Kayzen demo to a real organisation: people, sources, and the settings that matter.
Everything here is opt-in; defaults keep the demo behaviour.

## 1. People: who may sign in

TeamBrain only serves people it knows (a row in `app_user`, active, in an active workspace). Two ways in,
usable together:

**Directory import (recommended).** A workspace admin uploads the company directory, as CSV (from HR, or a
Google Workspace / Entra user export) or JSON:

```sh
curl -X POST "$API/api/v1/workspace/directory" -H "Authorization: Bearer $ADMIN_TOKEN" \
     -H "Content-Type: text/csv" --data-binary @people.csv
```

```csv
email,name,title,teams
priya@acme.com,Priya Shah,Engineer,eng;eng-platform
omar@acme.com,"Omar, Jr.",HR partner,hr
```

- Columns are matched by name (`email` required; `name` or `first name`/`last name`; `title`; `teams`/`groups`/
  `department`, several separated by `;`). Team keys use `a-z 0-9 . _ -` (spaces become `-`).
- JSON: `{"people":[{"email","name","title","teams":[...]}], "teams":[{"key","name","parent"}]}` builds a team tree.
- Re-importing is safe: people keep their id and sign-in; the teams of the people listed become exactly what the file
  says; people not listed keep theirs. `?disableMissing=true` disables everyone not in the file (never the importer).
- Audited as `directory.imported` (counts only).

**Just-in-time accounts.** With `TEAMBRAIN_AUTO_PROVISION=true`, someone signing in for the first time gets an
account automatically, or is bound to the imported person with the same email. Conditions: the token comes from the
web client, its `email_verified` is true, and its `tenant` claim names an active workspace. An address already bound
to another sign-in is never taken over. Disabled people stay disabled.

**Keycloak.** Each person needs the user attribute `tenant=<workspace slug>` (it becomes the token's `tenant` claim).
With a federated identity provider (Google, Entra ID, Okta), add a *hardcoded attribute* mapper on that provider so
every user it brings in gets the attribute.

Source accounts (Slack, Atlassian, Google) are matched to people by **verified email**; that's what lets someone read
what those tools share with them. It happens at every sync and right after a just-in-time sign-up.

## 2. Sources

Setup per source: [docs/connectors](../connectors/README.md). What's new:

| Setting | Source | Effect |
|---|---|---|
| `syncGroupMembers: true` | Google Drive | Reads Google Groups and their members (Admin Directory, read-only scope `admin.directory.group.readonly`; a Workspace admin must authorize). Files shared with a group then reach its members, nested groups included. Members are re-read every `groupRefreshMinutes` (30) and on every reconcile. If Google refuses, group shares keep granting nobody and the sync carries on. |
| `allowIssueCreation: true` | Jira (OAuth) | Also requests `write:jira-work`, needed for live actions (below). API-token connections act with the token owner's rights. |
| several connectors of one type | all | A workspace can connect two Jira sites, two Slack workspaces, etc. The first keeps the type as its *source key* (`jira`); later ones get `<type>.<name>` (`jira.eu`). Documents, permissions and deletions never mix between them. |
| webhooks | Confluence, Jira, Slack | Keep permissions fresh between reconciles; strongly recommended (see below). |

### Permission freshness for Confluence and Jira

A document whose permissions weren't confirmed in the last 10 minutes is re-checked at its source before it's shown.
Confluence and Jira need several API calls for that, so they get their own budget
(`teambrain.permissions.source-check-timeouts`: 1.5 s each; other sources 200 ms). A page of results is re-checked in
parallel, and a check that misses its budget keeps running in the background (up to 10 s) and stores the answer, so
the next request finds fresh permissions. Webhooks avoid most of these checks: configure them.

## 3. Content

- **Scanned PDFs and images** are read with OCR (Tesseract) when it's installed; the core image includes it with
  English. Other languages: add `tesseract-ocr-<lang>` to the image and set `TEAMBRAIN_OCR_LANGUAGES=eng+hin`.
  Turn off with `TEAMBRAIN_OCR_ENABLED=false`.
- **Several languages**: set `TEAMBRAIN_EMBEDDINGS_MODEL=paraphrase-multilingual` (768 dimensions, like the default;
  `ollama pull paraphrase-multilingual`) and `TEAMBRAIN_SEMANTIC_MIN_SCORE=0.3`. Existing chunks are re-embedded in the
  background (keyword search works meanwhile). Answers are written in the language of the question. Limits: keyword
  search can't split Chinese/Japanese text into words, and the agent's request patterns (counts, summaries, actions)
  are English.

## 4. What people can ask

| Ask | What happens |
|---|---|
| a question | the grounded answer pipeline, as before |
| "How many open high-priority tickets did the support team get last month, by assignee?" | an exact count over the tickets the asker can read (status, priority, team, project, type, assignee, dates, words), written by TeamBrain, not a model, with recent examples cited |
| "Summarize everything about Project Atlas" | a summary built from up to 40 passages, read in batches, every sentence checked against its sources |
| "Create a Jira task for the checkout outage" | a proposal; nothing happens until a person approves exactly that payload |
| anything else, with `TEAMBRAIN_AGENT_MODEL_PLANNER=true` | the model may choose read-only tools for it (it sees only the request; never proposals) |

## 5. Actions: simulated or live

`TEAMBRAIN_ACTION_MODE=simulated` (default) records what would have been created. `live` creates approved Jira issues
through the workspace's Jira connection, as its account:

- the payload's project key, or the connection's only configured project;
- labelled `teambrain` and `teambrain-<action id>`; a retry finds that issue instead of creating a second one;
- a refusal (permissions, missing project) is shown to the approver in words, and nothing is created.

Slack messages stay drafts in both modes: TeamBrain never posts to Slack.

## 6. Proving it with real accounts

`make test-live-connectors` runs the opt-in live tests (`TB_LIVE_*` variables, see
[docs/connectors](../connectors/README.md)). They sync, check that the connection works, print how long real permission
checks take per source, and with `TB_LIVE_GDRIVE_GROUPS=true` include Drive group members. Setting
`TB_LIVE_JIRA_CREATE_PROJECT=<KEY>` also creates **one real issue** in that project and checks the duplicate guard.
