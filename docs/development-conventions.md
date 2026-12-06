# Development Conventions

Short and practical. Update this file when a convention changes.

## Git branches

- `main` is always releasable: builds, tests pass, docs are accurate.
- Work happens on short-lived branches merged via pull request:

  | Prefix      | Use                           | Example                         |
  |-------------|-------------------------------|---------------------------------|
  | `feat/`     | New functionality             | `feat/m1b-docker-compose`       |
  | `fix/`      | Bug fix                       | `fix/acl-sync-null-group`       |
  | `docs/`     | Documentation only            | `docs/adr-0002-search`          |
  | `chore/`    | Tooling, build, dependencies  | `chore/gradle-wrapper`          |
  | `refactor/` | No behaviour change           | `refactor/search-ranking`       |
  | `test/`     | Tests only                    | `test/permission-leak-cases`    |

- Include the milestone id when the branch belongs to one (`feat/m1b-...`).

## Commit messages

Use [Conventional Commits](https://www.conventionalcommits.org/):

```
<type>(<optional scope>): <imperative summary, ≤ 72 chars>

<optional body: what and why, not how>
```

- Types: `feat`, `fix`, `docs`, `chore`, `refactor`, `test`, `build`, `ci`.
- Scopes are module or app names: `core`, `permissions`, `search`, `web`, `workers`,
  `infra`, `docs`.
- One logical change per commit. Do not mix refactors with behaviour changes.
- Never commit secrets, `.env` files, or generated data.

## Code formatting

Formatters will be configured in the build as each component is created; CI will
check them. Until then, follow these defaults:

| Language   | Planned tool                     |
|------------|----------------------------------|
| Java       | Not yet configured (deferred from M1-C to keep the build minimal). Until then: 4-space indent, ~120 columns, match surrounding code. The compiler runs with `-Xlint:all -Werror` |
| Python     | Ruff lint + format, configured in `kayzen/pyproject.toml`; checked by `make kayzen-test` and CI |
| TypeScript | Prettier + ESLint                |
| Markdown   | Wrap prose around 85 columns; tables and links may exceed it |

Do not reformat unrelated code in a change.

## Building and running `apps/core`

- Always use the Gradle wrapper (`apps/core/gradlew`) or the `make app-*` targets.
  Never require a global Gradle install. JDK 25 must be installed.
- `make app-build` must pass before you open a pull request. It compiles with
  warnings as errors and runs all tests, including Spring Modulith verification.
- New code goes into the module that owns it (see
  [architecture/modules.md](architecture/modules.md)). Public module API goes in the
  module's top-level package; everything else goes in sub-packages, package-private
  where possible.
- Adding a dependency between modules means editing `allowedDependencies` in the
  module's `package-info.java`. That change gets explicit review; if it changes the
  architecture, it also gets an ADR.
- REST endpoints live under `/api/v1` and return RFC 9457 problem details on errors.
  Never return exception messages or stack traces to callers.
- Do not expose additional actuator endpoints without review.
- Details: [apps/core/README.md](../apps/core/README.md).

## Tests

- Every behaviour change ships with tests.
- **Permission-related code requires negative tests** proving that unauthorized
  users get nothing — not just positive tests proving authorized users succeed.
- Spring Modulith boundary verification must pass for `apps/core`.
- Integration tests use real dependencies (Testcontainers: `@IntegrationTest` in
  `apps/core`) rather than mocks for anything touching the database, Kafka or S3.
- No `sleep` in tests; wait for async results with Awaitility and a timeout.
- Database changes are new Flyway migrations; never edit one that has been applied.
- Test data must be synthetic (see `kayzen/`); never real people's data.
- A check is reported as passing only if it was actually run.

## Documentation

- Update docs in the same pull request as the change.
- Clearly separate **implemented** from **planned** behaviour.
- Significant or hard-to-reverse decisions get an ADR in `docs/adr/`, numbered
  sequentially (`0002-<slug>.md`).
- Add a line to [CHANGELOG.md](../CHANGELOG.md) for user-visible changes, and update
  [results.md](results.md) when a measurement is re-run.
- Keep relative links valid.

## AI coding assistants

AI assistants (e.g. Claude Code) are used to draft code, tests, and documentation.

- Give the assistant a narrow, milestone-scoped task.
- **All AI-generated code must be reviewed by a human and tested before merge.**
  The author of the pull request is accountable for it as if they wrote it.
- AI output must not invent functionality: docs and status reports must match what
  actually exists and what was actually verified.
- Never paste secrets, customer data, or credentials into an AI prompt.
- Security-sensitive changes (permissions, auth, agents) receive extra review,
  regardless of who or what wrote them.
- AI-assisted commits may include a `Co-Authored-By` trailer.
