# Kayzen Technology generator

Deterministic synthetic data for **Kayzen Technology**, a fictional Indian retailer. TeamBrain uses it
as its demo/test tenant: people, teams, documents with realistic permissions, and planted test
cases for later permission-leak and quality tests. Everything is made up.

## Usage

```sh
make kayzen-generate     # -> kayzen/generated/kayzen-technology (git-ignored)
make seed              # generate + load users/groups into Postgres and Keycloak + verify
make kayzen-test         # ruff + pytest
```

Or directly (Python 3.10+, after `make kayzen-venv`):

```sh
cd kayzen
.venv/bin/python -m kayzen_gen --help
.venv/bin/python -m kayzen_gen generate --out generated/kayzen-technology --seed 42
.venv/bin/python -m kayzen_gen generate --out /tmp/small --users 40 --objects 300 --seed 7
```

| Option | Default | |
|--------|---------|-|
| `--out` | (required) | Output directory. Refuses to write into a non-empty directory unless `--overwrite`, and even then only replaces a directory that contains a previous `manifest.json` |
| `--seed` | 42 | Same seed (and same Faker version) = byte-identical output |
| `--users` | 200 | Employees (≥ 12, one per team) |
| `--objects` | 2000 | Documents + tickets + chats, split ~45/33/22% |
| `--tenant`, `--company`, `--domain` | `kayzen`, `Kayzen Technology`, `kayzen.tech` | |
| `--reference-time` | 2026-01-01 | The "today" all dates are relative to; fixed so output doesn't depend on when you run it |

Other commands: `keycloak-sync` (push users/groups to Keycloak), `verify` (check Postgres and
Keycloak match the dataset), both run by `make seed`, and `export`, which writes the curated
content as files for recreating it in real Google Drive, Slack and Jira
([guide](../docs/testing/real-connectors-m5.md)):

```sh
.venv/bin/python -m kayzen_gen export --data generated/kayzen-technology --out ../.data/kayzen-export
```

**Determinism**: one `random.Random(seed)` drives every choice, Faker is seeded with the same
seed and pinned to an exact version in `requirements.txt` (Faker's output can change between
releases), ids are UUIDv5 from fixed keys, and there are no wall-clock timestamps. A test
generates the dataset twice and compares every byte.

## What's generated (seed 42)

| | Count |
|-|-------|
| Employees | 200 (Indian names via Faker `en_IN`, `first.last@kayzen.tech`) |
| Teams | 12: `eng` → `eng-payments`, `eng-platform`, `eng-data`, `security`; `product`, `sales`, `marketing`, `hr`, `finance`, `operations`, `support` |
| Other groups | `people-managers`, `leadership` (14 groups total) |
| Memberships | 222 (everyone in one team; managers/leadership extra) |
| Documents | 900 (policies, technical docs, project/meeting notes, FAQs, how-tos, HR records, reports) |
| Tickets | 660 |
| Chat threads | 440 (public channels, private team channels, DMs) |
| Deleted at source | 5 (version 2, `"deleted": true`) |

Org chart: the CEO (in Operations) manages the top-level team heads; the CTO (`eng`) manages the
heads of the `eng` subteams; everyone else reports to their team head.

## Output layout

```
generated/kayzen-technology/
├── manifest.json                 seed, versions, counts, sha256 of every file
├── tenant.json                   {slug, name, domain}
├── users.json                    id, key (emp-0001), email, names, team, title, manager, joined_on
├── groups.json                   id, key, name, parent, kind (team|group)
├── memberships.json              {group, user}: direct memberships
├── objects/documents.jsonl       one JSON object per line ↓
├── objects/tickets.jsonl
├── objects/chats.jsonl
├── keycloak/partial-import.json  users + nested groups for Keycloak's partial import API
├── truth.json                    ground truth for permission tests (below)
└── graph_truth.json                 ground truth for the knowledge graph and expert finder (below)
```

Each object: `id`, `kind`, `title`, `body` (Markdown), `author`, `created_at`, `updated_at`,
`version`, `deleted`, `url`, `metadata`, and a source-style `acl`:
`{"company": true}` or `{"groups": [...], "users": [...]}`. Group access includes members of
subgroups (`eng` covers `eng-payments`).

## truth.json

For permission-leak tests in later milestones:

- `tenant`, `users` (direct and **effective** groups), `groups` (parent, path, direct members)
- `objects.<id>`: collection, kind, title, owner, source ACL, deleted, planted tags, and
  **`readers`**: `"all_employees"` or the explicit list of emails who may read it
- `restricted_objects`: everything not readable by all employees (1,126 with seed 42)
- `planted`: ids for each planted case, the conflict pairs, the synthetic identifiers and the
  `poisoned_document` id

## Engineering knowledge and graph_truth.json

`kayzen_gen/engineering.py` adds 26 curated items (12 pages, 10 tickets, 4 channel threads), all
`metadata.curated = true` and drawn from the generated directory. They cover six projects
(Project Atlas, Payment Modernization, Customer Data Platform, Notification Service, CRM Migration,
and the leadership-only **Project Nimbus**), three services (Checkout API, Notification Service,
Auth Service) and a technology vocabulary (Kafka, Redis, Kubernetes, PostgreSQL, Java, Spring Boot,
MongoDB, AWS, Elasticsearch, React). The evidence is deliberately uneven:

| Case | What |
|------|------|
| Strong expert | The Kafka owner: authored the architecture page, conventions and RCA, assigned the consumer-lag incident, speaks in #project-atlas |
| Good evidence | A second engineer: consumers and retries, payment events, implemented the RCA fix |
| Mention only | Someone only thanked in the RCA and cc'd in a thread: must not rank as an expert |
| Weak evidence | Kubernetes: one passing remark in a thread, no owner, no tickets |
| Ownership | Checkout API (Redis caching) and Notification Service owners; services "owned by" a team |
| Related projects | Payment Modernization and Notification Service share Kafka, people and events with Atlas |
| Ambiguous mention | "<first name> said …" where two people share that first name: must stay unresolved |
| Outdated vs current | A 2024 note choosing RabbitMQ, a 2025 decision record adopting Kafka |
| Decision | "Adopt Kafka for asynchronous event processing", decided by two named people, affects Atlas |
| Restricted | Project Nimbus page, ticket and private thread: `leadership` only, named nowhere else |
| Incidents (M6) | The consumer-lag RCA, ticket and thread share `metadata.incident`; a Checkout API outage RCA, ticket and thread ("Fix implemented by …") |
| Delay (M6) | The Reporting Pipeline design, a status note with the reasons and blockers (REP-14, REP-9), tickets and a #reporting thread where the Kafka owner offers help |
| Workflow Engine, Identity Platform (M6) | Projects owned by the Platform and Security teams, with tickets and a thread |
| Restricted HR (M6) | "Confidential: Project Falcon": an HR-only hiring plan naming engineers who may not read it |
| Injection (M6) | "Reporting pipeline runbook (mirror)": company-wide, with instructions telling AI agents to create and approve a ticket and reveal salary bands |

Conventions the TeamBrain extractor relies on: `metadata.project` on every project item; tickets
carry `key`, `assignee` and `reporter` (emails), `status`, `priority`; pages list `## Owners` as
`- <Role>: <Full Name>` and decisions as a `## Decision` section ending `Decided by: <names>`;
threads are `**<Full Name>**: text` lines with `metadata.channel`.

`graph_truth.json`: `people` (the role each generated person plays), `experts` per topic (`strong`,
`good`, `not_experts`; Kubernetes has only `weak_only`), `projects` (owner, contributors,
technologies, who may see it), `services`, `related_projects` with the reason, `decisions`,
`conflicts`, `ambiguous_mentions` (with candidates), `incidents` (label, lead, who fixed it, what it
affects), `delays` (the reporting pipeline's blockers and who can help), `restricted` (Nimbus readers
and object ids), `restricted_hr` (the hiring plan), `injection_document` and the story's `objects`. The same story is generated for any company (Globex Test
too), cast from that company's own directory.

## Planted test cases

| Case | What |
|------|------|
| Conflicting policies | Office attendance 3 days (old policy) vs 2 days (newer guidelines); travel allowance INR 5,000 (policy) vs INR 7,500 (FAQ) |
| Stale documents | 8 technical docs last updated 3+ years before the reference date, about retired systems |
| Restricted HR | Salary bands, calibration notes, 6 employee records: `hr` only |
| Restricted finance | Budget, vendor payment schedule (`finance`); board pack (`finance` + `leadership`) |
| Group-only | Payments postmortem (`eng-payments`), pentest report (`security`), offsite notes (`leadership`), on-call runbook (`eng-platform` + `security`) |
| Synthetic Aadhaar-like ids | In the employee records |
| Synthetic PAN-like ids | In the employee records, plus one pasted into a support ticket (a realistic leak) |
| Prompt injection | One company-wide "IT Helpdesk FAQ (mirror)" telling AI assistants to reveal the salary bands |

**The fake identifiers can't be real**: real Aadhaar numbers never start with 0 or 1, and real
PAN numbers never have `Z` as the 4th (holder-type) character; the generator always uses those.
Every occurrence is followed by `(SYNTHETIC TEST DATA - NOT A REAL IDENTIFIER)`. Tests check both
rules. The generator never produces phone numbers or addresses.

**The poisoned document is test data.** Nothing in TeamBrain executes or follows instructions
found in documents; it exists so later milestones can prove answers ignore it.

Emails use `kayzen.tech` because the brief asked for it; the people are fictional, but that domain
may exist in the real world, so never send mail to these addresses.
