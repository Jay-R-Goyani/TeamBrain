# Knowledge graph and Expert Finder (M6)

TeamBrain turns the company's documents into a graph of who works on what, what each project
uses, who decided what and who resolved which incident. On top of it sits an Expert Finder that
recommends people; it feeds chat answers and the [agents' tools](agents.md). **Every relationship has evidence, and nothing is shown to someone who can't
read that evidence.** Storage decision: [ADR 0006](../adr/0006-knowledge-graph-storage.md).

```mermaid
flowchart LR
    C[Connector sync] --> D[(document)]
    D --> I[Indexing: text, chunks]
    I --> X[Graph worker: extract]
    DIR[Identity directory] --> X
    X --> E[(graph_entity / alias)]
    X --> R[(graph_edge)]
    X --> V[(graph_evidence)]
    Q[Expert Finder / graph API / chat] --> R
    Q --> V
    V -. "document ids" .-> P{READABLE + canRead<br/>for this user}
    P --> A[Only facts with readable evidence]
```

## Model

| Entity | From | Example |
|---|---|---|
| `PERSON` | the identity directory only (never invented from text) | Shaurya Loke, Platform Engineer |
| `TEAM` | directory groups | Platform |
| `PROJECT` | `project` metadata, `#project-x` channels, "Project X" in titles or repeatedly in text | Project Atlas |
| `SERVICE` | `service` metadata, "<Name> API / Service" names | Checkout API |
| `TECHNOLOGY` | a curated vocabulary with aliases (`k8s` = Kubernetes, `postgres` = PostgreSQL) | Kafka |
| `TOPIC` | a curated vocabulary | Consumer lag, Authentication, Incident response |
| `DECISION` | "Decision" sections and "Decision:" lines | Adopt Kafka for asynchronous event processing… |
| `INCIDENT` | `incident` metadata (one label shared by an RCA, its ticket and its thread), or an RCA / incident ticket by title (not a chat) | Checkout API outage |

Relationships form a closed set. Each allows only its own kinds of entity, and this is checked in
code (`Relation.check`):

| Relationship | From → to | Meaning |
|---|---|---|
| `MEMBER_OF` | person → team | directory membership |
| `OWNS` | person → project, service | listed as an owner |
| `WORKED_ON` | person → project, service | assigned, authored, reported, or took part in its channel |
| `MENTIONED` | person → project, service | named in its documents, **nothing more** |
| `WORKED_WITH` | person → technology, topic | a direct role in a document about it |
| `DISCUSSED` | person → technology, topic | said it themselves in a thread |
| `MADE` | person → decision | named in or as the decision's makers |
| `RESOLVED` | person → incident | incident lead or owner, the incident ticket's assignee, "Fix implemented by <Name>" |
| `WORKED_ON` / `MENTIONED` | person → incident | author or reporter of its documents, spoke in its thread / only named |
| `USES` / `INVOLVES` | project, service → technology / topic | described in its (non-chat) documents |
| `INVOLVES` | incident → technology, topic | what the incident's documents are about |
| `OWNED_BY` | project, service → team | "Owned by <Team>", "Team: <Team>" under Owners |
| `AFFECTS` | decision, incident → project, service | the decision's or incident's document is about it |

"Related projects" isn't stored. It's computed on request from shared technologies, people, teams
and topics.

## Evidence

Every edge has one or more `graph_evidence` rows: the document, the passage (chunk ordinal), a
snippet (at most 300 characters), the evidence kind, a weight, the document's date and the
extractor version. The kinds, strongest first:

| Kind | Example | Weight |
|---|---|---|
| `owner` | "- Event pipeline owner: Shaurya Loke" | 5.0 |
| `assigned` | ticket assignee | 4.0 |
| `authored` | document author (not for tickets: their author only filed them) | 3.0 |
| `decided` | named in a decision | 2.5 |
| `reported` | ticket reporter | 1.5 |
| `participated` | a line in a thread (`**Name**: …` or Slack's `Name (time): …`) | 1.5 |
| `described` | a project's document mentions a technology | 1.0 |
| `mentioned` | anyone else named | **0, never counts** |
| `directory` | team membership | — |

## Entity resolution

- **People:** an email, an `@handle` (the email's local part), or an exact full name that only one
  person in the tenant has. A first name alone, or a full name two people share, stays
  **unresolved**. It's counted per document for diagnostics and never attached to anyone. People
  are matched within the tenant only; two companies' Rahul Sharmas are different entities.
- **Projects:** normalized keys, so "Project Atlas", "Atlas" and `#project-atlas` are one
  entity. Every surface form is stored as an alias for audit and search. A ticket's bare project
  key (`MOB`) never creates a project; it resolves only to a project already known by that key
  (`ATLAS-12` in a Project Atlas ticket teaches that `ATLAS` is Atlas's key).
- **Technologies and topics:** the vocabulary decides. Ordinary words ("react", "spark", "go")
  don't count; "React" with its capital does.

## Pipeline

1. Indexing finishes a document version, which puts it in `graph_document_state` as pending.
   Documents that declare their project go first, so the project names they introduce are known
   when other documents mention them.
2. `GraphProcessing` (a background worker every 5 s, `teambrain.graph.worker-enabled`) extracts the
   facts with the rules extractor (version `rules-v3`; a version change reprocesses everything) from the
   document's indexed passages and replaces its old evidence in one transaction.
   This is idempotent: reprocessing changes nothing.
3. Deleted documents lose their evidence. Edges and non-directory entities left without evidence
   are removed (garbage collection per batch).
4. Failures retry with exponential backoff (30 s base) and are parked as `failed` after 5
   attempts. Admins see them and can **reprocess** the workspace: a rebuild from the documents.
   Document evidence, relationships and the entities they supported are dropped and re-extracted
   (people and teams keep their ids; other entities get new ids and their names from the current
   extractor), and the graph is complete again within seconds on the demo data.
5. People and teams are refreshed from the directory every 10 minutes.

Metrics: `teambrain.graph.documents{outcome}`, `teambrain.graph.duration`, `teambrain.graph.experts`.

## Permissions

The graph stores no permissions of its own. A fact is visible to a user only when **at least one
piece of its evidence is in a document that user can read**. This is checked with the same SQL
predicate as search (`DocumentSearch`: tenant, ACL, not deleted, permissions complete) and then
the late check (`DocumentAccess.canRead`, which re-verifies stale permissions and denies on doubt).

- People and teams (the directory) are visible to everyone in the tenant while active. What a
  profile shows about them still needs readable evidence.
- Projects, services, technologies, topics and decisions exist for a user only through readable
  evidence. A leadership-only project doesn't appear in search, details, related projects, expert
  topics or chat context for anyone else.
- Expert scores are computed per request from readable evidence only.
- Revocation is immediate (no reprocessing), and deletion removes the evidence.
- The tenant always comes from the token. Every query is tenant-scoped, and another tenant's
  entity ids return 404.
- Admin diagnostics show a failed document's title only if the admin can read that document.

## Expert Finder

`ExpertFinder.find(user, question)`:

1. **Topics:** technologies and topics from the vocabulary, plus projects and services named in the
   question, keeping only those visible to the user.
2. **Evidence:** person → topic relationships (`WORKED_ON`, `OWNS`, `WORKED_WITH`, `DISCUSSED`).
   For a technology, people who worked on a project that uses it also count, as an indirect hint.
   With no topic in the question, it falls back to the people behind the documents whose words
   match it (semantic-only matches don't count). A question naming a "Project X" the user can't see
   gets no one, exactly as for a project that doesn't exist, so the answer can't reveal it.
3. **Score per person:**
   - Per document, the strongest piece of evidence counts fully and the others at 25%. Several
     messages in one thread add up to +1.
   - Each document is capped at 6 points.
   - Evidence halves in weight every 365 days (recency).
   - Independent documents add +0.5 each beyond the first, up to +2.
   - Indirect project evidence counts at 30% and is capped below "good" on its own.
   - Mentions add nothing.
4. **Label:** computed from the same evidence *without* the recency decay. It describes how much
   evidence exists; the age only affects the order.
   - **Strong:** at least 8 points, with direct evidence (owner, assignee, author or decision) in
     at least 2 separate documents. Owning one design that uses Kafka isn't strong evidence of Kafka
     experience; owning it and the Kafka conventions page is.
   - **Good:** at least 3.5 points.
   - **Limited:** anything less.
5. **Insufficient evidence:** when no one reaches "good", the result has `insufficient: true` and
   says *"We couldn't find enough evidence to confidently identify an expert."* Limited
   candidates are still listed, labelled as such.
6. **Explanations:** each expert carries up to 4 reasons ("Assigned 'ATLAS-12: …'", "Named as an
   owner in '…'", "Discussed Kafka in '#project-atlas: …' (3 messages)", "Worked on Project
   Atlas, which uses Kafka ('…')"). Each reason links to its document and passage, and the result
   also lists related projects and technologies.

All weights and thresholds are `teambrain.graph.*` settings. The score is a ranking heuristic,
not a probability.


## Matching the question to what it's about

When a question names something specific (a project, service or technology) and its words also
match a broad topic, only the specific things count: "Who owns the Checkout API?" is scored on the
Checkout API, not on everyone who touched payments.

## Chat

- **People questions** ("who knows…", "who worked on…", "who can help…", "who owns…", "best person
  to ask", "expert") run the Expert Finder. The experts' evidence passages become the model's first
  sources, and a short ranked list tells it who was found and which sources back them. The model
  still cites the sources; citations are validated as before. The answer carries `experts`.
  They're also stored with the message, and their evidence documents count for revocation, so a
  reopened chat hides the answer if any of them becomes unreadable.
- **Questions naming known projects, services or technologies** get up to 3 graph evidence
  passages added to the search evidence. "Similar / related projects" questions also bring the
  related projects' evidence. This enhances retrieval; it doesn't replace search.
- **Conflicts** (an old note says Atlas uses RabbitMQ; the newer decision says Kafka) aren't
  hidden. Both relationships keep their dated evidence, and the prompt rules already tell the
  model to prefer the newer source. Since `rules-v3` a sentence that *replaces* a technology
  ("replacing the RabbitMQ prototype", "migrated from X to Y", "instead of X") is no evidence of
  using it, and agent summaries mark a technology seen only in sources much older than the rest
  ("only in sources up to 2024-03-12 … check whether it was replaced").
- **Ownership questions** ("Who owns Project Atlas?") rank first the people whose visible
  ownership evidence names a primary role for the thing asked about: Owner, Engineering manager,
  Lead, Project/Tech/Team lead, Service owner (services only), or "<its own name> owner/lead"
  ("Payments lead" for Payment Modernization). Others follow by score. Incidents named in a
  question are matched among the visible ones before the limit applies.

## API

| Method | Path | Returns |
|---|---|---|
| GET | `/api/v1/experts?q=&limit=` (limit ≤ 10) | `{query, topics[{id,type,name,detail}], experts[Expert], insufficient, message}` |
| GET | `/api/v1/graph/entities?q=&type=&limit=` (limit ≤ 25) | `[{id,type,name,detail}]` |
| GET | `/api/v1/graph/entities/{id}` | `{id,type,name,detail,relationships[{type,direction,other,strength,evidenceCount,evidence[…]}]}`, 404 if not visible |
| GET | `/api/v1/graph/entities/{id}/related` | `[{entity, reasons[], score}]` |
| GET | `/api/v1/graph/entities/{id}/graph?depth=1|2&maxNodes=5..60` | `{center, nodes[{id,type,name,detail,depth}], edges[{source,type,target,strength,evidenceCount}], truncated}`: the neighbourhood, nearest and strongest first, mentions left out; 404 if not visible |
| GET | `/api/v1/workspace/graph` (workspace admin) | entities by type, relationships, evidence, documents `{processed, pending, failed}`, last run, extractor version, unresolved mentions, recent failures |
| POST | `/api/v1/workspace/graph/reprocess` (workspace admin) | 202 `{queued}` |

The `Expert` shape is `{personId, name, title, team, email, strength: "strong"|"good"|"limited",
score, reasons[{text, kind, documentId, title, source, docType, passage, updatedAt}], related[…]}`.
Answers (`POST /api/v1/answers`, the SSE `answer` event, stored messages) gain `experts: Expert[]`.

The API is rate-limited per user (120/min), validates its inputs, and returns problem-detail
errors.

### Exploring

The entity page's **Connections** map calls the neighbourhood endpoint: one hop by default, two on
request, at most 60 nodes, strongest relationships kept when the cap cuts. Every edge shown has
evidence the user can read; a node appears only through such an edge (or from the directory).
Dashed edges mean limited evidence. `/graph` is the search-first entry: type a name, filter by kind,
open an entity, expand. The whole graph is never drawn.

## Measured (Kayzen dataset, this laptop)

From `./gradlew performanceTest --tests '*GraphPerformanceTests'`, 16 CPUs, Testcontainers
PostgreSQL 17:

| | Result |
|---|---|
| Extraction | 1,937 documents in 3.1 s (≈ 627 docs/s); 527 relationships, 801 evidence rows |
| Expert search | p50 20 ms, p95 154 ms |
| Entity detail | p50 6 ms, p95 8 ms |
| Related projects | p50 10 ms, p95 12 ms |
| Chat graph context | p50 5 ms, p95 6 ms |

## Limits and future work

- **Rules, not a model.** Extraction finds what follows the conventions: metadata, Owners and
  Decision sections, "Fix implemented by" lines, speaker lines, the vocabulary. Free-form prose ("Rahul led the load test")
  isn't understood. An LLM extractor with a fixed JSON schema could add facts as a separate
  `extractor_version` with lower weights, keeping the evidence rules. It isn't implemented.
- **The vocabulary is curated.** Technologies outside it aren't recognized until added.
- **First names aren't resolved,** even when only one person in a thread could be meant.
- Real connector data has fewer conventions than the demo data: Drive documents have no Owners
  sections, and Confluence authors arrive as account ids that only resolve through source
  identities. Expect thinner graphs from real sources until extraction covers more patterns.
