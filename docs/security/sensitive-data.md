# Sensitive-data detection

The sensitive-data worker ([workers/sensitive-data](../../workers/sensitive-data/README.md)) looks for
credentials and personal data in every document TeamBrain indexes, so a workspace's admins learn
where an AWS key, a private key or a list of card numbers is lying around and can get it removed or
rotated at the source. It reports what it found; it never changes who can read a document and never
hides or redacts anything by itself.

## What is detected

| Category | Types (severity) |
|---|---|
| Credentials | private key blocks (high), AWS access key ids and secret keys (high), GitHub tokens (high), Slack tokens (high) and webhooks (medium), Google API keys (high), JWTs (medium), `password=` / `api_key:` style assignments with a random-looking value (medium) |
| Personal data | payment card numbers (high, issuer prefix + Luhn), Aadhaar numbers (high, Verhoeff), US Social Security numbers (high, SSA rules), IBANs (medium, mod-97), Indian PANs (medium), email addresses (low), phone numbers in international or North American format (low) |

What is scanned is a document's title and its **indexed passages**: exactly the text search, previews,
citations and answers can show. The full rules, the checks that cut false positives and the tests are
in the [worker's README](../../workers/sensitive-data/README.md#detectors).

## What is stored, and what never is

Per document (`sensitive_scan`, `sensitive_finding`, migration V19): tenant, document, the version
that was scanned, scanner name and version, scan time, and per finding type: category, severity, the
number of distinct values, the numbers of the first 20 passages they occur in, and whether the title
has one.

**Never stored, logged or sent to core:** the matched values themselves, hashes of them, or any
surrounding text. The worker counts distinct values with SHA-256 digests held in memory for one
document and drops them when the document is done. Its logs carry ids, versions, outcomes and
per-type counts. Core's API rejects anything that isn't a well-formed type, category, severity, count
or passage number, so a buggy or compromised worker can't smuggle a value into the database either
(types are `[a-z][a-z0-9_]{0,63}`, the scanner name is restricted to a version-like string).

Findings are deleted with their document: when a document is deleted (TeamBrain keeps the row as a
tombstone) a listener removes them after the deletion commits, listings hide deleted documents in the
meantime, a report for a deleted document is refused, and removing a document row cascades. A report
older than the stored scan is ignored, so a redelivered message can't bring back findings of an older
version.

## Who can see findings

- **Workspace admins** (`GET /api/v1/workspace/sensitive-findings`, Admin → Overview): their own
  tenant only (from the token). For each document they see the source, severity, types, counts and
  scan time; the **title and link only if they could open the document themselves** (the same rule
  as graph failures), otherwise "a document you don't have access to". The link opens the normal
  preview, which re-checks access.
- **Employees** don't see findings. Search, answers and permissions are unaffected.
- **The worker** reads text through core's internal API (`/api/v1/internal/**`) with its own service
  account: realm role `teambrain-worker` **and** a token issued to client `teambrain-worker`
  (`teambrain.auth.worker-clients`), the same role-plus-client rule as the platform admin API. The
  role on a person, or in a token of any other client, is refused; the worker's token opens nothing
  else (no user behind it, so every employee and admin endpoint answers 403). It is a privileged
  system reader across tenants, like indexing: it names the tenant from the Kafka event and a
  document of another tenant is not found. **Every text read is audited** (`sensitive.text_read`,
  actor `service:teambrain-worker`, document id and version) and shows in the workspace's audit trail
  under Admin → Activity → Scanner (kept out of "Everything", where one event per document would bury
  the rest).
- Kafka carries ids only (`DocumentChanged`), never content.

Tests: `SensitiveFindingsApiTests` (worker token accepted; employee, workspace admin, platform admin,
web-client and other-client tokens refused; cross-tenant 404 without writes; 409 until indexed;
stale reports ignored; deletion and cascade; titles only for readable documents), the worker's
`test_no_matched_value_reaches_the_logs_or_the_report`, `PermissionArchitectureTests`
(`documents::sensitive` is used by the `sensitive` module only).

## Limits

- **False positives** are expected: a random order number that passes Luhn and starts like a card
  (about one in ten of those), 12-digit numbers that pass Verhoeff, high-entropy sample values next to
  `password`, realistic example data in documentation. Findings are leads for a person, not verdicts.
  Deliberately ignored: AWS's documented `EXAMPLE` keys, the card networks' published test numbers,
  documentation email domains, fictional 555-01xx phone numbers.
- **False negatives:** credentials without a recognisable shape or name, bare passwords in prose,
  names and postal addresses (no NLP; see the README for adding Microsoft Presidio), numbers in
  unusual formats, content OCR didn't read, text beyond the indexing limits.
- **Freshness:** a document is scanned after it's indexed (seconds normally). One that isn't indexed
  within an hour is given up on until its next change; if indexing fails for good, it isn't scanned.
  A document indexed again without a new version (e.g. after a re-index) isn't re-scanned.
- Findings don't (yet) feed any policy: nothing is excluded from search or answers because of them.
