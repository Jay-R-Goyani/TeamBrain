# Web app (`apps/web`)

Two experiences in one React app:

- **Employees** get a chat: ask a question about the company, get an answer written from the
  company's connected sources they can access, with every source one click away.
- **Workspace admins** get `/admin`: connect sources, watch them sync, see who's in the workspace.

Stack: React 19, TypeScript, Vite, React Router, TanStack Query, Tailwind CSS 4 with design tokens,
Radix primitives (dialog, dropdown menu), Zod, `react-markdown` + `remark-gfm` for answers, Vitest,
Playwright.

## Routes

| Route | Screen |
|-------|--------|
| `/` | New chat: "What would you like to know about {workspace}?", the composer, suggested questions |
| `/c/:id` | A conversation (history from the server, new turns streamed) |
| `/search` | Search company knowledge: filters, highlighted results, pagination, previews |
| `/documents/:id` | A document preview (access re-checked) |
| `/people` | Find people: who has worked on a technology, project or problem, with the evidence for each suggestion |
| `/entities/:id` | A person, project, technology, service, incident or decision: its relationships, each with strength and evidence; a Connections map (1–2 hops) |
| `/graph` | Explore the knowledge graph: search by name, filter by kind, open an entity |
| `/admin` | Workspace overview (admins only) |
| `/admin/connections` | Connected sources, sync state and actions; add a source |
| `/admin/users` | People and groups from the identity provider; enable/disable access |
| `/admin/activity` | Agent runs and proposed actions (counts, limits) and the workspace audit trail |
| `/auth/callback` | Keycloak sign-in return |

`/ask` and `/ask/:id` (before the redesign) redirect to `/` and `/c/:id`.

## Employee app

- **Sidebar** (collapsible; a drawer on phones): New chat, Search company knowledge, a filter
  for your chats, history grouped Today / Yesterday / Previous 7 days / Previous 30 days / Older,
  rename and delete per chat, and the user menu at the bottom: name, workspace (with a **Demo**
  badge for sample workspaces), Workspace admin (admins only), Sign out.
- **Composer**: grows with the text, Enter sends, Shift+Enter is a new line, the send button
  turns into Stop while an answer is being written (the server stops generating too).
- **Messages**: the question on the right; the answer on the left, rendered as Markdown (lists,
  headings, tables, code; never raw HTML) with numbered citation chips. Only citations the server
  validated become chips. Under the answer: source chips (icon by kind: page, ticket, chat), copy,
  good/bad feedback with a reason, and ask again.
- **While answering**: every message goes through the agent (`/agent/tasks/stream`). The agent's
  concise activity lines appear one per step and are ticked off as they finish ("Understanding
  your request", "Searching company sources", "Finding people with relevant experience", "Writing
  the answer"); tool names and internals are never shown. Then the draft (whole, checked sentences
  only), replaced by the validated answer. Stop tells the server to cancel the run, then drops the
  stream. A plain question has no tool steps and behaves exactly as before.
- **Proposed actions**: when the request asked for one ("Create a Jira task for…", "Draft a Slack
  message to #channel about…"), an action card follows the answer: target system, every payload
  field in full, why, impact, risk, the evidence it was built from, and Approve / Edit / Reject.
  Approve sends the hash of the payload on screen; Edit saves a new payload that needs a fresh
  approval. Execution is simulated in this environment and the card says so, before and after.
  Reopening the chat shows each action with its current status.
- **Not enough information**: an honest reply with a link to search instead; nothing is invented.
- **People who may help**: when a question is about people ("Who knows Kafka?"), the answer
  carries expert cards under the text: name, title and team, a strength label (Strong / Good /
  Limited evidence), the reasons (each a piece of evidence linking to its document) and related
  projects or technologies. The written answer still cites real documents.
- **Find people** (`/people`): the same cards for a topic typed directly; when the evidence is thin
  it says so ("We couldn't find enough evidence…") instead of naming someone.
- **Explore knowledge graph** (`/graph`): search people, teams, projects, services, technologies,
  incidents and decisions by name, filter by kind, open one. Nothing the viewer can't see exists.
- **Entity pages**: relationships grouped as they read from that entity ("Worked on", "Uses",
  "Contributors", "Owned by", "Resolved by"), each expandable to its evidence; a **Connections**
  map (inline SVG, one hop, expandable to two, strongest first, dashed for limited evidence; click
  a node to recentre); projects list similar projects with the reason (shared technologies, people
  or teams). Nothing appears unless a document the viewer
  can open supports it; a 404 looks the same whether it doesn't exist or isn't visible.
- **Preview** (side sheet): title, source, author, date, the cited passage highlighted; "Open in
  <tool>" for real sources. Sample documents have no original to open, and say so.

## Admin

- **Knowledge graph** (on the Overview): entities and relationships extracted, documents still to
  process, failures, unmatched name mentions, and Reprocess.
- **Overview**: connected sources and their health, searchable documents (and how many are still
  indexing or failed), people and groups, last successful sync, failed syncs in 24 h, search
  index and model status. Every number comes from the workspace API. A demo workspace says so.
- **Connections**: each source with its status (Connected, Syncing, Sync failed, Finish
  connecting, Reconnect needed, Paused), account, searchable / found / failed counts, last sync
  and last error; Sync now, Reconnect, Pause/Resume, Disconnect (with confirmation). "Add a
  source" lists the integrations the server supports; ones it doesn't are "Coming soon". The
  connect dialog explains what is read, asks for what that connector needs (the company's own
  OAuth app, or an API token), and sends OAuth sources to the provider's consent screen; the
  callback returns to this page. Syncing progress updates every few seconds.
- **Users & groups**: search people, see their groups, disable or re-enable access (not your own).
- **Activity**: agent runs in the last 24 h, proposals awaiting approval, the limits in force, and
  the audit trail filtered by category (agent runs, actions, security), with the actor's name.

The admin area is shown only to users with the Keycloak realm role `teambrain-workspace-admin`;
the API enforces the same, for the admin's own workspace only.

## Security in the browser

- The tenant and the user come from the token; the UI never chooses either.
- No HTML from the server or the model is rendered (Markdown without raw HTML; snippets as text
  segments); only http(s) links, opened with `rel="noopener noreferrer"`.
- Query cache keys start with the user's subject; previews aren't cached.

## Design

Neutral surfaces like a chat app, one indigo accent for the brand mark, links and citations; ink
(near-black) for primary actions. System fonts, 16 px answers at 1.7 line height. Light and dark
follow the OS. Accessibility: skip link, landmarks, labelled icon buttons, menus and dialogs from
Radix (keyboard and focus handled), `aria-live` while answers stream, `prefers-reduced-motion`.

## Development

```sh
make web-install && make web-dev   # http://localhost:5173, API proxied to TEAMBRAIN_API (default :8080)
make web-build && make web-test
make e2e                           # Playwright against the running stack
```

E2E variables: `TB_E2E_PASSWORD` (the demo password), `TB_E2E_ADMIN_USER` (Kayzen's workspace
admin, printed by `make seed`), `TB_E2E_OTHER_TENANT_USER` (a user of a second tenant).
