# CI

GitHub Actions workflow: [`.github/workflows/ci.yml`](../.github/workflows/ci.yml). Runs on pull
requests, pushes to `main`, and manually. Read-only token; superseded runs on the same ref are
cancelled.

| Job | Steps | Covers |
|-----|-------|--------|
| `core` | JDK 25 (Temurin), Gradle cache, `./gradlew build` in `apps/core` | Compile with `-Werror`; every unit test; Spring Modulith verification and boundary-violation fixtures; integration tests on Testcontainers (Postgres/pgvector, Kafka 4.3, SeaweedFS): migrations, version guard, ACL persistence, cursor, events to Kafka, idempotent sync, Acme and handbook (fixture git repos) connectors, admin API. Test report uploaded on failure |
| `acme` | Python 3.12, `ruff check`, `ruff format --check`, `pytest` in `acme/` | Generator determinism, counts, nesting, ACL truth, planted cases, fake-id rules |
| `config` | `docker compose config` with `.env.example`, `bash -n` on scripts, realm JSON | Compose file and required variables, script syntax |

Design choices:

- No network access to the GitLab handbook in CI: handbook tests build their own git repos.
- No `sleep`-based assertions: async checks use Awaitility with timeouts.
- Nothing is skipped conditionally. If Docker isn't available the integration tests fail
  rather than silently passing.
- The full local workflow (`make up && make seed && make ingest`, Keycloak) is not run in CI;
  it is verified manually (see [project-progress.md](project-progress.md)).

Locally, `make test` runs the same Java and Python suites. The workflow was linted with
`actionlint` (0 findings); it has **not yet run on GitHub** because this repository hasn't been
pushed with it.
