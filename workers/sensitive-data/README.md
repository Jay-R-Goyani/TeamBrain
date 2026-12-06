# sensitive-data worker

Finds credentials and personal data in TeamBrain's documents so workspace admins can see where they
are (Admin → Overview → Sensitive data) and get them removed or rotated at the source. It consumes
`DocumentChanged` from the Kafka topic `connector.changes`, reads each changed document's indexed
text from core, scans it, and reports **types, counts and passage numbers** back. Matched values
never leave the worker; core never has them.

Security view (what is stored, who sees it, limits): [docs/security/sensitive-data.md](../../docs/security/sensitive-data.md).
Decision record: [ADR 0010](../../docs/adr/0010-sensitive-data-worker.md).

```
connector sync ──► core: document stored ──► DocumentChanged ──► Kafka connector.changes
                         │                                              │ group "sensitive-data"
                         ▼                                              ▼
                   indexing (async) ─► chunks         worker: GET  /internal/documents/{id}/text  (409 until indexed)
                                                              scan passages + title
                                                              PUT  /internal/documents/{id}/sensitive-findings
                                                                    │
                   workspace admin ◄── GET /workspace/sensitive-findings ◄── core: sensitive_scan / sensitive_finding
```

## How it works

- **What is scanned:** the document's *indexed* passages (the chunks search, previews and answers
  are built from) plus its title, so the worker sees exactly what TeamBrain can show. Locations are
  passage numbers; the admin panel links to the preview at the first one.
- **Events:** `CREATED` / `UPDATED` are scanned. `PERMISSIONS` needs nothing (same text; who may read
  a document is never the scanner's business). `DELETED` cancels a scan still waiting; core deletes
  the document's findings itself (listener on the deletion, plus a foreign-key cascade).
- **Timing:** core publishes the event when the document is stored, and indexing runs afterwards
  (every few seconds). Until the event's version is indexed, core answers **409** with `Retry-After`.
  The document then waits in memory with exponential backoff (5 s doubling to 5 min, at least
  `Retry-After`) while the partition keeps flowing: later events are processed, but the committed
  offset can't pass the waiting one. A newer event for the same document replaces the waiting one.
  After `SENSITIVE_NOT_INDEXED_MAX_WAIT_SECONDS` (1 h) of 409s the document is given up on and logged
  (indexing is off or stuck; its next change scans it again). When too many documents wait
  (`SENSITIVE_MAX_PENDING`), fetching pauses until some finish.
- **Delivery:** at-least-once. Auto-commit is off; an offset is committed only once it and every
  earlier offset of its partition are reported or deliberately skipped. A crash re-delivers the rest
  and the report is idempotent: `PUT` keyed by document and the scanned version, replaced as a whole;
  a report older than the stored scan is acknowledged as `stale` and changes nothing.
- **Failures:** core or Keycloak unreachable, 5xx, 429: retried with backoff, without a limit (nothing
  is committed, so nothing is lost). 401 after one token renewal, or 403: the worker stops with exit
  code 2 (credentials or roles are wrong; restarting won't help). Any other 4xx: logged and skipped.
- **Shutdown:** SIGTERM/SIGINT finish the current document, commit finished offsets and leave the
  group. Documents still waiting are re-delivered to whoever consumes next.

### Core API

Role `teambrain-worker` in a token of client `teambrain-worker` (client credentials). The worker has
no tenant of its own; it names the tenant from the event, and a document of another tenant is
simply not found.

| Call | Answers |
|---|---|
| `GET /api/v1/internal/documents/{id}/text?tenantId=&version=` | 200 `{documentId, tenantId, sourceVersion, title, passages[{ordinal, heading, content}]}` once indexed at `version` or later (`sourceVersion` = the version actually indexed, reported back); 409 + `Retry-After` not indexed yet; 422 indexing gave up; 404 unknown, deleted or another tenant's. Every 200 is audited (`sensitive.text_read`) |
| `PUT /api/v1/internal/documents/{id}/sensitive-findings` | Body `{tenantId, sourceVersion, scanner, findings[{type, category, severity, count, passages, inTitle}]}` (≤ 100 types, ≤ 20 passages each; `[]` = scanned, clean). 200 `{"outcome": "stored" \| "stale"}`; 404 unknown/deleted; 422 version the document doesn't have; 400 malformed |

## Detectors

Each detector is a type (stored by core), a category, a severity, a compiled pattern and an optional
check that validates the match and gives its canonical form. `count` is the number of **distinct**
values (passages overlap, so occurrences can't be counted exactly); the canonical form makes
`4539 1488 0343 6467` and `4539148803436467` one value. Values are hashed in memory to count them,
then dropped.

| Type | Category | Severity | Match | Cuts false positives with |
|---|---|---|---|---|
| `private_key` | secret | high | `-----BEGIN … PRIVATE KEY-----` (PEM, OpenSSH, PGP, encrypted) | needs a key body after it, or the header at the end of a passage (long keys span passages) |
| `aws_access_key_id` | secret | high | `AKIA`/`ASIA`/`ABIA`/`ACCA` + 16 base32 | AWS's documented `…EXAMPLE` keys are ignored |
| `aws_secret_access_key` | secret | high | 40 base64 chars after an `aws…secret` name | same `EXAMPLE` rule |
| `github_token` | secret | high | `ghp_`/`gho_`/`ghu_`/`ghs_`/`ghr_` + 36+, `github_pat_` + 82 | exact prefixes and lengths |
| `slack_token` | secret | high | `xoxb-`/`xoxp-`/… with numeric segments | structure |
| `slack_webhook_url` | secret | medium | `https://hooks.slack.com/services/T…/B…/…` | structure |
| `google_api_key` | secret | high | `AIza` + 35 | exact length |
| `jwt` | secret | medium | `eyJ….eyJ….…` | the header must decode to JSON with `alg` |
| `secret_assignment` | secret | medium | `password=`, `api_key:`, `client_secret` … with a value | value ≥ 8 chars, not only letters, Shannon entropy ≥ 3.0 bits/char (`SENSITIVE_ENTROPY_THRESHOLD`), not a placeholder (`<…>`, `${…}`, `****`, `change-me`, `example`…) or code (`os.environ[…]`) |
| `credit_card` | pii | high | 13–19 digits, optionally in groups of 4–6 | known issuer prefix, Luhn, uniform separators; the networks' published test numbers (4111…, 4242…) ignored |
| `iban` | pii | medium | country code + check digits + groups | the country's length and the mod-97 check |
| `aadhaar` | pii | high | 12 digits `NNNN NNNN NNNN`, first digit 2–9 | Verhoeff check digit; not part of a longer digit run |
| `indian_pan` | pii | medium | `AAAPA9999A` | the 4th letter must be a holder type (P, C, H, F, A, T, B, L, J, G) |
| `us_ssn` | pii | high | `NNN-NN-NNNN` (dashed only) | SSA rules (no 000, 666 or 9xx area, no 00 group, no 0000 serial), famous sample numbers ignored |
| `email` | pii | low | address | documentation domains (`example.com`, `.test`, `.example`, `.invalid`, `.localhost`) ignored |
| `phone` | pii | low | `+<country> …` (9–15 digits) or `(415) 555-2671` | strong formats only (no bare digit runs); North American fiction numbers (555-01xx) ignored |

**Known limits.** False negatives: secrets without a recognisable shape or name (a bare password in
prose, a generic hex token not next to a keyword), unseparated 12-digit Aadhaar numbers next to other
digits, phone numbers without a country code, names and addresses (no NLP), anything in images that
OCR didn't turn into text, and text past the indexing limits (25 MB, 2 M characters). False
positives: a random 16-digit order number that happens to pass Luhn and starts like a card (~1 in
10 of those), 12-digit numbers that pass Verhoeff (1 in 10), high-entropy values assigned to a
`password`/`secret` key in sample configs, and real-looking example data in documentation. Findings
are hints for a person to check, not verdicts.

### Choosing and adding detectors

- `SENSITIVE_DETECTORS=email,phone,…` runs only those built-ins (default: all).
- `SENSITIVE_DETECTOR_PLUGINS=package.module:factory,…` adds detectors: the factory takes no
  arguments and returns objects with `name` (`[a-z][a-z0-9_]*`), `category` (`secret`/`pii`),
  `severity` (`high`/`medium`/`low`) and `find(text)` yielding canonical values (or
  `RegexDetector(name, category, severity, pattern, check)`). The package must be importable in the
  worker's environment. Core needs no change: it stores any well-formed type.

**Microsoft Presidio (not included).** For NLP entities (person names, locations) Presidio can be
added as an optional extra, e.g. `[project.optional-dependencies] presidio = ["presidio-analyzer>=2.2"]`
plus a spaCy model (`python -m spacy download en_core_web_lg`, several hundred MB, which is why it isn't
a default), and a plugin:

```python
# sensitive_data_presidio.py
from presidio_analyzer import AnalyzerEngine


class PresidioDetector:
    category = "pii"

    def __init__(self, analyzer, entity, name, severity, min_score=0.6):
        self.analyzer, self.entity, self.min_score = analyzer, entity, min_score
        self.name, self.severity = name, severity

    def find(self, text):
        for result in self.analyzer.analyze(text=text, entities=[self.entity], language="en"):
            if result.score >= self.min_score:
                yield text[result.start : result.end].lower()


def detectors():
    analyzer = AnalyzerEngine()
    return [
        PresidioDetector(analyzer, "PERSON", "person_name", "low"),
        PresidioDetector(analyzer, "LOCATION", "location", "low"),
    ]
```

with `SENSITIVE_DETECTOR_PLUGINS=sensitive_data_presidio:detectors`. Expect far more findings (every
name in every document) and slower scans; keep its severity low.

## Running

Prerequisites: [uv](https://docs.astral.sh/uv/) (it fetches the Python in `.python-version`), the
local stack (`make up`), and the Keycloak client: put `TEAMBRAIN_WORKER_CLIENT_SECRET` in `.env`
(see `.env.example`) and run `make seed`, which creates the confidential client `teambrain-worker`
with the `teambrain-worker` role.

```sh
make app-run      # core on 127.0.0.1:8080
make worker-run   # the worker on this machine, settings from the repo's .env
# or in Docker (compose profile "workers"; core still on the host):
make worker-up    # make worker-down to stop
```

A new consumer group starts at the beginning of the topic, so the first run scans every document
that ever changed (documents never indexed are given up on after the wait limit).

| Variable | Default | |
|---|---|---|
| `TEAMBRAIN_WORKER_CLIENT_SECRET` | (required) | Secret of the Keycloak client |
| `TEAMBRAIN_WORKER_CLIENT_ID` | `teambrain-worker` | |
| `TEAMBRAIN_API_URL` | `http://127.0.0.1:8080` | Core |
| `TEAMBRAIN_TOKEN_URL` | `http://localhost:${KEYCLOAK_HOST_PORT:-18080}/realms/teambrain/protocol/openid-connect/token` | |
| `TEAMBRAIN_TOKEN_HOST_HEADER` | — | `Host` for token requests: from a container, `localhost:18080`, so a dev-mode Keycloak puts the issuer core trusts into the token |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:${KAFKA_HOST_PORT:-19092}` | |
| `KAFKA_TOPIC` / `KAFKA_GROUP_ID` | `connector.changes` / `sensitive-data` | |
| `KAFKA_AUTO_OFFSET_RESET` | `earliest` | Where a new group starts |
| `SENSITIVE_RETRY_INITIAL_SECONDS` / `SENSITIVE_RETRY_MAX_SECONDS` | `5` / `300` | Backoff |
| `SENSITIVE_NOT_INDEXED_MAX_WAIT_SECONDS` | `3600` | Give up waiting for indexing |
| `SENSITIVE_MAX_PENDING` | `500` | Waiting documents before fetching pauses |
| `SENSITIVE_HTTP_TIMEOUT_SECONDS` | `30` | |
| `SENSITIVE_DETECTORS`, `SENSITIVE_DETECTOR_PLUGINS`, `SENSITIVE_ENTROPY_THRESHOLD` | all, none, `3.0` | See above |
| `LOG_LEVEL` | `INFO` | |
| `TEAMBRAIN_ENV_FILE` | — | A `KEY=value` file read for anything not in the environment (`make worker-run` passes `.env`) |

**Logs** are JSON lines with ids, versions, outcomes and per-type counts
(`{"msg": "scanned", "document": …, "scannedVersion": 7, "outcome": "stored", "findings": {"aws_access_key_id": 1}}`).
Never document text, titles or matched values; exceptions are logged by type.

## Tests

```sh
make worker-test   # ruff check, ruff format --check, pytest
```

Every detector has true positives and realistic false positives (UUIDs, hashes, order numbers failing
Luhn, test cards, AWS example keys, placeholders, code references). The consumer loop runs against a
fake Kafka consumer, a fake clock and core mocked with respx: commit only after a report, 409 retry
without holding up the partition, give-up, supersede and delete, backpressure, rebalance, token
renewal, fatal credentials, and that no matched value reaches the logs or the report payload. Test
secrets are assembled at runtime (`tests/samples.py`) so no file holds a scanner-triggering literal.
