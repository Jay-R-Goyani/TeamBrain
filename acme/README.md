# Acme Retail generator

Deterministic synthetic data for **Acme Retail**, a fictional Indian retailer. TeamBrain uses it
as its demo/test tenant: people, teams, documents with realistic permissions, and planted test
cases for later permission-leak and quality tests. Everything is made up.

## Usage

```sh
make acme-generate     # -> acme/generated/acme-retail (git-ignored)
make seed              # generate + load users/groups into Postgres and Keycloak + verify
make acme-test         # ruff + pytest
```

Or directly (Python 3.10+, after `make acme-venv`):

```sh
cd acme
.venv/bin/python -m acme_gen --help
.venv/bin/python -m acme_gen generate --out generated/acme-retail --seed 42
.venv/bin/python -m acme_gen generate --out /tmp/small --users 40 --objects 300 --seed 7
```

| Option | Default | |
|--------|---------|-|
| `--out` | (required) | Output directory. Refuses to write into a non-empty directory unless `--overwrite`, and even then only replaces a directory that contains a previous `manifest.json` |
| `--seed` | 42 | Same seed (and same Faker version) = byte-identical output |
| `--users` | 200 | Employees (≥ 12, one per team) |
| `--objects` | 2000 | Documents + tickets + chats, split ~45/33/22% |
| `--tenant`, `--company`, `--domain` | `acme`, `Acme Retail`, `acme.in` | |
| `--reference-time` | 2026-01-01 | The "today" all dates are relative to; fixed so output doesn't depend on when you run it |

Other commands: `keycloak-sync` (push users/groups to Keycloak), `verify` (check Postgres and
Keycloak match the dataset). `make seed` runs both.

**Determinism**: one `random.Random(seed)` drives every choice, Faker is seeded with the same
seed and pinned to an exact version in `requirements.txt` (Faker's output can change between
releases), ids are UUIDv5 from fixed keys, and there are no wall-clock timestamps. A test
generates the dataset twice and compares every byte.

## What's generated (seed 42)

| | Count |
|-|-------|
| Employees | 200 (Indian names via Faker `en_IN`, `first.last@acme.in`) |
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
generated/acme-retail/
├── manifest.json                 seed, versions, counts, sha256 of every file
├── tenant.json                   {slug, name, domain}
├── users.json                    id, key (emp-0001), email, names, team, title, manager, joined_on
├── groups.json                   id, key, name, parent, kind (team|group)
├── memberships.json              {group, user}: direct memberships
├── objects/documents.jsonl       one JSON object per line ↓
├── objects/tickets.jsonl
├── objects/chats.jsonl
├── keycloak/partial-import.json  users + nested groups for Keycloak's partial import API
└── truth.json                    ground truth for tests (below)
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

Emails use `acme.in` because the brief asked for it; the people are fictional, but that domain
may exist in the real world, so never send mail to these addresses.
