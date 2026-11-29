# Testing the knowledge graph with real Slack and Google Drive

The M5 test suite never needs real accounts: the Kayzen Technology demo dataset covers everything
(`make seed && make ingest`). This guide is for checking the graph against the real Slack and
Google Drive connectors with free accounts. Everything you create here is **demo data** for a
fictional company; don't use a workspace or Google account that holds real company data.

## 1. Export the demo content as files

```sh
cd kayzen
.venv/bin/python -m kayzen_gen export --data generated/kayzen-technology --out ../.data/kayzen-export
```

```
.data/kayzen-export/
├── drive/*.md          one file per document (architecture pages, decision record, RCA, plans, ...)
├── slack/<channel>.md  one script per channel: each message as "- **Full Name**: text"
└── jira/issues.csv     the tickets (key, summary, description, assignee, reporter, status, ...)
```

Every file starts with a "DEMO DATA" line. `.data/` is git-ignored.

## 2. Slack test workspace (free plan)

1. Create a workspace at https://slack.com/get-started (free), e.g. "Kayzen Technology (demo)".
2. Create the channels from `slack/` (all public): `#project-atlas`, `#payments-modernization`,
   `#customer-data-platform`, `#mobile-launch`, `#pricing`. `#nimbus-private` should be a
   **private** channel, to check that private content stays restricted.
3. Post the messages from each `slack/<channel>.md` in order, one message per line.
4. Create the app at https://api.slack.com/apps → *Create New App* → *From scratch*, in that
   workspace. Under *OAuth & Permissions* → *Bot Token Scopes* add exactly what TeamBrain's Slack
   connector requests (`SlackConnectorFactory`):
   - `channels:read`, `channels:history`, `users:read`, `users:read.email`
   - only if you'll enable private channels: `groups:read`, `groups:history`
5. *Install to Workspace*, copy the **Bot User OAuth Token** (`xoxb-…`).
6. Invite the app to every channel it should read (`/invite @YourApp`). The connector reads only
   channels the bot is a member of, and private channels only when "include private channels" is on.
7. In TeamBrain sign in as the workspace admin (`aarush.nath@kayzen.tech`) → **Connect company
   tools** → **Slack** → *Bot token* → paste the token (and choose whether to include private
   channels) → **Connect and sync**. For the OAuth flow instead, add
   `http://localhost:8080/api/v1/oauth/callback` as a redirect URL in the app and use the app's
   client ID and secret.
8. Wait for the connection to show **Connected** with a document count.

What to expect, and the limits of a one-person test:

- Messages are attributed to the Slack account that posted them. If you post everything yourself,
  every message is *yours*: the graph will learn the projects, technologies and decisions, but
  person evidence from Slack points at you. TeamBrain links Slack users to its own users by
  verified email, so to see real people you need Slack members whose emails match TeamBrain users
  (in the demo directory those are `@kayzen.tech` addresses, which you can't receive mail at).
  Names written inside a message ("Pahal said …") are only mentions, never authorship.
- The connector stores a thread as lines of `Display Name (time): text`, not the `**Name**:` form
  the demo dataset uses.
- Free Slack workspaces show only the last 90 days of history, and the API returns the same; older
  messages won't sync.

### Reading channels and seeing your own messages

- **Public channels are joined automatically** (setting "Read all public channels", on by default;
  needs the `channels:join` scope). Channels someone removes the app from are not joined again.
  Private channels still need `/invite @<your app>`. If the app is in no channel and can't join, the
  connection shows **Reconnect needed** with the reason instead of syncing nothing; reconnect to
  grant the scope.
- **Slack messages are only visible to TeamBrain users mapped to a Slack account** (by verified
  email, or by an admin). The demo company's people have made-up `@kayzen.tech` addresses, so
  nobody would match your real Slack accounts. Add yourselves to the demo company instead: create
  `kayzen/local-people.json` (git-ignored) and re-seed:

  ```json
  [{"name": "Your Name", "email": "you@gmail.com", "team": "eng", "title": "Engineer", "admin": true}]
  ```

  `make seed` adds these people (with Keycloak logins, password `TEAMBRAIN_DEMO_PASSWORD`, `admin`
  making them workspace admins) and changes nothing else about the company. The next Slack sync maps
  your Slack accounts by verified email; sign in at http://localhost:5173 with that email.

## 3. Google Drive test data (free account)

1. Use a separate Google account for testing. Create a folder **Kayzen Technology (demo)** in My Drive.
2. For each file in `drive/`, create a Google Doc with the same title and paste the content
   (*File → Open* also imports `.md` as plain text).
3. Sharing decides who can read each doc in TeamBrain. Only these two are understood as "everyone in
   the company":
   - **Public on the web** (anyone can find it): fine here because the content is fictional;
   - shared with your Google Workspace domain *and* discoverable, with that domain listed in the
     connector's `tenantDomains` (not available on a personal Gmail account).

   "Anyone with the link" alone maps to *nobody* (TeamBrain can't tell who has the link), and a doc
   shared with a person maps to that person's TeamBrain user only if their Google email matches one.
4. Google Cloud (free): create a project at https://console.cloud.google.com → *APIs & Services*:
   - enable the **Google Drive API**;
   - *OAuth consent screen*: External, **Testing**, add your test Google account under *Test users*;
     scope `https://www.googleapis.com/auth/drive.readonly`;
   - *Credentials* → *Create credentials* → *OAuth client ID* → **Web application**, authorized
     redirect URI `http://localhost:8080/api/v1/oauth/callback`.
5. In TeamBrain → **Connect company tools** → **Google Drive** → paste the client ID and secret →
   **Continue to Google Drive** → approve with the test account → you're sent back to Connections
   while the first sync runs.

Limits in testing mode: only the listed test users can authorize, and Google expires refresh tokens
of apps in testing mode after **7 days**. After that the connection shows **Reconnect needed**;
reconnecting fixes it. Publishing the app for real would need Google's verification, because
`drive.readonly` is a restricted scope.

## 4. Verify the graph

After the sync:

- the **People** finder: "Who knows Kafka?" should rank the author of the Kafka architecture page and
  the RCA first (or, with the single-account limit above, attribute that evidence to you);
- the project pages of `Project Atlas` should list Kafka, Java, Spring Boot, PostgreSQL and AWS,
  with the RabbitMQ note shown as outdated;
- `Project Nimbus` must not appear for anyone outside leadership. In Slack it lives in a private
  channel; in Drive keep it shared with one person only.

`kayzen/generated/kayzen-technology/graph_truth.json` lists what the demo dataset should produce;
the same expectations apply to the exported copy, apart from authorship as described above.
