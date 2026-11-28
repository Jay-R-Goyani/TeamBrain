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
| Java       | Spotless with google-java-format or Palantir format (decided in the core milestone) |
| Python     | Ruff (lint + format)             |
| TypeScript | Prettier + ESLint                |
| Markdown   | Wrap prose around 85 columns; tables and links may exceed it |

Do not reformat unrelated code in a change.

## Tests

- Every behaviour change ships with tests.
- **Permission-related code requires negative tests** proving that unauthorized
  users get nothing — not just positive tests proving authorized users succeed.
- Spring Modulith boundary verification must pass for `apps/core`.
- Integration tests use real dependencies (e.g. Testcontainers) rather than mocking
  the database for permission-filtered queries.
- A check is reported as passing only if it was actually run.

## Documentation

- Update docs in the same pull request as the change.
- Clearly separate **implemented** from **planned** behaviour.
- Significant or hard-to-reverse decisions get an ADR in `docs/adr/`, numbered
  sequentially (`0002-<slug>.md`).
- Update [project-progress.md](project-progress.md) when a stage changes status,
  including the verification that was run.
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
