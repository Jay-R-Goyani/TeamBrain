# CI

GitHub Actions workflow: [`.github/workflows/ci.yml`](../.github/workflows/ci.yml). Runs on pull
requests, pushes to `main`, and manually. Read-only token; superseded runs on the same ref are
cancelled.

| Job | Steps | Covers |
|-----|-------|--------|
| `core` | JDK 25 (Temurin), Gradle cache, `./gradlew build` in `apps/core` | Compile with `-Werror`; every unit test; Spring Modulith verification and boundary-violation fixtures; integration tests on Testcontainers (Postgres/pgvector, Kafka 4.3, SeaweedFS): migrations, version guard, permission sync and quarantine, identities, cursor/resume, reconcile sweeps, events to Kafka, admin API with JWT roles; Google Drive, Confluence, Jira and Slack connectors against in-process fake APIs (OAuth, rate limits, webhooks, deletions); Kayzen and handbook connectors; the knowledge graph (extraction incl. incidents, evidence, permissions, exploration, the Kayzen graph truth) and the agents (planner, tools, limits, cancellation, prompt injection, restricted data, approvals at-most-once, audit). Before the build, the Kayzen dataset is generated (seed 42) so `KayzenTruthOracleTests` can't be skipped (`TB_REQUIRE_KAYZEN_DATA`). The permission suites run in the build: targeted tests, the Kayzen truth oracle, and the jqwik leak suite, which fails the build on any leak, wrong denial, or fewer than 10,000 checks. Then the deterministic evaluations run as a gate (`./gradlew evaluation`: the search/answer evaluation and the Kayzen product evaluation `KayzenEvaluationTests` — ownership, experts, incidents, investigation, unknown facts, restricted HR/leadership content, prompt injection, planner intent, graph accuracy; zero security failures, quality floors; reports uploaded), and `performanceTest` runs report-only (`TB_PERF_ENFORCE=false`). Leak, revocation and performance summaries go to the job summary. Live tests (tag `live`) are excluded. Reports uploaded on failure |
| `web` | Node 24, `npm ci`, `npm audit --omit=dev --audit-level=high` | No known high/critical vulnerabilities in shipped dependencies; generated API types match `docs/api/openapi.json`; type-check; oxlint; Vitest unit tests; production build |
| `kayzen` | Python 3.12, `ruff check`, `ruff format --check`, `pytest` in `kayzen/` | Generator determinism, counts, nesting, ACL truth, planted cases, fake-id rules |
| `mcp-server` | Python 3.12, uv (`uv sync --locked`), `ruff check`, `ruff format --check`, `pytest` in `apps/mcp-server` | Device sign-in polling and expiry, token refresh and the credentials file, error mapping, every tool's request and output, prompt-injection markers, core only ever receiving the user's own token, the command over stdio; Keycloak and core are faked (respx) |
| `sensitive-data` | Python from `.python-version`, uv (`uv sync --locked`), `ruff check`, `ruff format --check`, `pytest` in `workers/sensitive-data/` | Detectors (true positives and realistic false positives), the consumer loop against a fake Kafka and a mocked core (409 retry, commit only after a report, stale reports, rebalances), no matched value in logs or reports |
| `config` | `docker compose config` for the dev and deploy stacks with their example envs, `bash -n` on every script, realm JSON, gitleaks over the whole history (`.gitleaks.toml`) | Compose files and required variables, script syntax, no committed secrets |
| `images` | Buildx with the GitHub cache: `apps/core`, `apps/web` and `workers/sensitive-data` images (not pushed); the web image must refuse to start without `OIDC_AUTHORITY`, then serve `/healthz`, its runtime `config.js` and a CSP naming the identity provider | The Dockerfiles build from a clean checkout; the web image's runtime configuration |

Design choices:

- No network access to the GitLab handbook in CI: handbook tests build their own git repos.
- No live Google/Atlassian/Slack calls or credentials: those connectors run against fake APIs
  (`src/test/java/com/teambrain/connectors/fakes`). `make test-live-connectors` is opt-in and local.
- No `sleep`-based assertions: async checks use Awaitility with timeouts.
- Nothing is skipped conditionally. If Docker isn't available the integration tests fail
  rather than silently passing.
- The full local workflow (`make up && make seed && make ingest`, Keycloak) is not run in CI;
  it is verified manually (see [results.md](results.md)).

Locally, `make test` runs the same Java and Python suites. The workflow was linted with
`actionlint` (0 findings). Whether it has run on GitHub depends on whether the branch has been pushed;
it hadn't been at the time of writing.
