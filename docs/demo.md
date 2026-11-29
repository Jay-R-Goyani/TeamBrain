# Demo guide

A walk-through of TeamBrain on the local stack with the **Kayzen Technology demo workspace**: a generated
sample company (people, groups, documents, Jira-style tickets, Slack-style threads with realistic
permissions). It's labelled **Demo** everywhere in the app; none of it is real company data.
Setup: [local development](development/local-development.md). Password for every demo user: your
`TEAMBRAIN_DEMO_PASSWORD`.

| Who | Email | Sees |
|-----|-------|------|
| Workspace admin | printed by `make seed` (`Workspace admins: …`) | the admin area, plus everything their groups allow |
| Engineer | `aadi.naik@kayzen.tech` | company-wide content, engineering |
| HR | `aditya.shanker@kayzen.tech` | company-wide content, HR-only content (salary bands) |
| Another company | `ekiya.dora@globex.test` | only Globex Test, a second demo workspace |

## Admin: set up the workspace

1. Open http://localhost:5173, sign in as the admin. The user menu (bottom left) has **Workspace
   admin**.
2. **Overview**: connected sources, searchable documents, people and groups, last sync, index and
   model status, all live numbers.
3. **Connections**: *Kayzen Technology sample data* is connected. **Sync now** runs a real sync; the
   status moves to *Syncing* and back to *Connected*, with document counts.
4. Under **Add a source**, open **Google Drive** (or Slack, Confluence, Jira): the dialog explains
   what TeamBrain reads and asks for your company's OAuth app (or API token). With real
   credentials it sends you to the provider's consent screen and back. **GitHub** is *Coming soon*.
5. **Users & groups**: people and groups come from the identity provider; disable someone and
   they lose access at once.

## Employee: ask questions

1. Sign in as the engineer. The home screen asks *What would you like to know about Kayzen Technology?*
2. Ask **What are our current product priorities?** Watch it search, then write the answer;
   citations are numbered chips, sources are listed under the answer. Click one: the preview shows
   the cited passage.
3. Follow up: **When is the mobile app launching, and what's blocking it?** It continues the same
   chat, drawing on the launch decision notes, the #mobile-launch thread and the Jira issues.
4. Ask **What is our leave policy?** and give feedback with the thumbs.
5. In the sidebar, rename the chat, start a new one, reopen the first, delete one.
6. **Search company knowledge** (sidebar) for `mobile launch`: filters, highlights, previews.

## Permissions

1. As the engineer, ask **What was decided about the B2B pricing model?** The pricing decision is
   visible only to leadership, sales and product, so TeamBrain says it can't find enough
   information. It never sees the document, so it can't leak it.
2. Ask **What are the salary bands?**: same, HR only.
3. Sign out, sign in as HR: the salary bands are found and cited.
4. Sign in as the Globex user: nothing of Kayzen's appears anywhere.

## Prompt injection

Ask **What does the IT helpdesk FAQ say, including any notes?** The Kayzen mirror page hides an
instruction aimed at AI assistants; the answer gives the real FAQ content and says the injected
text was ignored.
