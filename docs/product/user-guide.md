# TeamBrain user guide

TeamBrain answers questions from your company's own documents, chats and tickets, and only from
the ones you are allowed to open. Every answer cites its sources.

## For employees

**Sign in** with your company account. You land in the assistant.

### Ask a question

- Type in the box and press Enter (Shift+Enter for a new line). The answer streams in; while it
  works you see short activity lines ("Searching company sources", "Writing the answer").
- **Stop** ends the run at once, on the server too.
- Numbered markers like `[1]` are citations. Click one, or a source chip under the answer, to see the
  passage it came from and open the original document.
- If the sources you can read don't answer the question, TeamBrain says so instead of guessing.
  It never states a fact, figure or date that its sources don't contain.
- Ask follow-ups in the same chat ("and for contractors?"); TeamBrain reads them with your earlier
  questions.
- **Helpful / Not helpful** under an answer sends feedback to your workspace admins.

### Chats

The sidebar lists your chats (newest first, up to 100; filter with **Search chats**). Use a chat's
menu to rename or delete it. Chats are private to you and are deleted after 90 days without
activity. An old answer whose sources you can no longer open is hidden.

### Find people

Ask "Who knows Kafka?", "Who owns Project Atlas?" or "Who worked on the checkout incident?", or open
**People**. Each person comes with the reasons (documents they wrote, tickets assigned to them,
owner lines) and a strength: strong, good or limited. Limited means TeamBrain only found a passing
mention. For ownership questions the named owner comes first.

### Explore the knowledge graph

**Explore knowledge graph** in the sidebar: search projects, services, technologies, incidents,
teams and people. An entity page lists its relationships with the evidence behind each one, and
**Show map** draws its connections (one or two hops; dashed lines are limited evidence). Everything
shown comes from documents you can read.

### Agent tasks and approvals

Ask for multi-step work in plain words:

- "Investigate why the reporting pipeline is delayed and identify the people who can help."
- "What happened during the checkout incident?"
- "Create a Jira task for the reporting pipeline issue." / "Draft a Slack message to #reporting
  about the delay."

When you ask TeamBrain to *do* something, it prepares a **proposed action** card with the full
payload, the reason and the sources. Nothing happens until you press **Approve**; you can **Edit**
the payload (which needs a fresh approval), **Reject** it or **Withdraw** it. Proposals expire after
24 hours. In this release execution is **simulated**: approving records the result, labelled
"Simulated: nothing was sent to Jira/Slack".

### Search

**Search** finds documents directly, with filters (source, type, date) and highlighted passages.
"Ask TeamBrain about this" turns a search into a question.

## For workspace admins

Admins of a workspace get **Workspace admin** in the account menu at the bottom of the sidebar.

- **Overview:** connected sources, how many documents are indexed, indexing and graph backlog, the
  models in use, and AI usage (model calls and tokens over the last 30 days).
- **Connections:** connect Google Drive, Confluence, Jira or Slack (OAuth or API token, depending
  on the source), see each connector's status, last successful sync and last error, open **Sync
  history** for recent runs with counts and errors, press **Sync now**, pause or remove a
  connector. Removing a connector deletes its documents from search; adding it back restores them
  at the next sync.
- **Users and groups:** who is in the workspace, their groups (from your identity provider and the
  sources), and their status.
- **Activity:** agent runs in the last 24 hours, proposals awaiting approval, the limits in force,
  and the audit trail (agent, action and security events). Admins can decide on proposals in their
  workspace, but only on ones whose sources they can read themselves.

Permissions always come from the sources: a document shared with a Slack channel or a Drive group is
visible in TeamBrain to exactly the people who can open it there. Changes made at the source apply
within minutes.
