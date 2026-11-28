# CI

GitHub Actions workflow: [`.github/workflows/ci.yml`](../.github/workflows/ci.yml). Runs on pull
requests, pushes to `main`, and manually. Read-only token; superseded runs on the same ref are
cancelled.

| Job | Steps | Covers |
|-----|-------|--------|
| `core` | JDK 25 (Temurin), Gradle cache, `./gradlew build` in `apps/core` | Compile with `-Werror`; every unit test; Spring Modulith verification and boundary-violation fixtures; integration tests on Testcontainers (Postgres/pgvector, Kafka 4.3, SeaweedFS): migrations, version guard, permission sync and quarantine, identities, cursor/resume, reconcile sweeps, events to Kafka, admin API with JWT roles; Google Drive, Confluence, Jira and Slack connectors against in-process fake APIs (OAuth, rate limits, webhooks, deletions); Acme and handbook connectors. Before the build, the Acme dataset is generated (seed 42) so `AcmeTruthOracleTests` can't be skipped (`TB_REQUIRE_ACME_DATA`). The permission suites run in the build: targeted tests, the Acme truth oracle, and the jqwik leak suite, which fails the build on any leak, wrong denial, or fewer than 10,000 checks. Then `performanceTest` runs report-only (`TB_PERF_ENFORCE=false`). Leak, revocation and performance summaries go to the job summary. Live tests (tag `live`) are excluded. Reports uploaded on failure |
| `acme` | Python 3.12, `ruff check`, `ruff format --check`, `pytest` in `acme/` | Generator determinism, counts, nesting, ACL truth, planted cases, fake-id rules |
| `config` | `docker compose config` with `.env.example`, `bash -n` on scripts, realm JSON | Compose file and required variables, script syntax |

Design choices:

- No network access to the GitLab handbook in CI: handbook tests build their own git repos.
- No live Google/Atlassian/Slack calls or credentials: those connectors run against fake APIs
  (`src/test/java/com/teambrain/connectors/fakes`). `make test-live-connectors` is opt-in and local.
- No `sleep`-based assertions: async checks use Awaitility with timeouts.
- Nothing is skipped conditionally. If Docker isn't available the integration tests fail
  rather than silently passing.
- The full local workflow (`make up && make seed && make ingest`, Keycloak) is not run in CI;
  it is verified manually (see [project-progress.md](project-progress.md)).

Locally, `make test` runs the same Java and Python suites. The workflow was linted with
`actionlint` (0 findings). Whether it has run on GitHub depends on whether the branch has been pushed;
it hadn't been at the time of writing.
