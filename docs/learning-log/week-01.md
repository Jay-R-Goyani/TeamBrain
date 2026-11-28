# Learning Log — Week 01

- **Week of:** 2026-11-23
- **Milestone:** M1-A — Repository foundation

## What was done

- Created the repository skeleton, documentation, `.gitignore`, `Makefile`, and
  milestone tracker.
- Recorded the first architecture decision:
  [ADR 0001 — Modular monolith](../adr/0001-modular-monolith.md).

## Concepts to study this week

- **Spring Modulith:** how modules are detected from packages, how
  `ApplicationModules.verify()` enforces boundaries, and event publication between
  modules.
- **Permission-aware retrieval:** why filtering must happen inside the retrieval
  query (pre-filtering) rather than after ranking, and how ACLs propagate from
  documents to chunks.
- **Hybrid search in PostgreSQL:** pgvector similarity search combined with
  `tsvector` full-text search, and ways to merge the two rankings (e.g. reciprocal
  rank fusion).
- **Architecture Decision Records:** when a decision deserves an ADR.

## Decisions and their reasons

- Modular monolith over microservices: consistency of permission enforcement and
  low operational cost matter more than independent scaling at this stage.
- Unimplemented `make` targets fail loudly instead of printing success, so nobody
  mistakes a placeholder for a working command.

## Open questions

- Which component owns the mapping between a Keycloak user and their identities in
  each source system (Google, Atlassian, Slack, GitHub)?
- How fresh must permission sync be before content is hidden as "stale"?
- ~~Which build tool layout for `apps/core`?~~ Resolved in M1-C: a single,
  self-contained Gradle project in `apps/core` with its own wrapper.

## M1-C: Spring Boot core and Spring Modulith (2026-11-28)

What was built: `apps/core` with 13 declared modules, a ping endpoint, health
probes, and problem-detail errors. See
[apps/core/README.md](../../apps/core/README.md).

Concepts learned:

- **Spring Modulith modules = direct sub-packages** of the application package.
  The top-level package is the module's API; sub-packages are internal.
- **`allowedDependencies`** in `package-info.java` turns the architecture document
  into a test. `allowedDependencies = {}` means "nothing allowed"; omitting the
  annotation means "anything allowed".
- **Test the test.** `ModuleBoundaryEnforcementTests` uses broken fixtures to prove
  the verification can actually fail. A mutation test on real code (temporarily
  making `answers` use `documents`) failed the build as intended.
- **Package-private classes** give a second, compiler-level boundary: `javac`
  refused cross-module access before Modulith even ran.
- **Spring Boot 4 changes:** modular starters (`spring-boot-starter-webmvc`,
  `...-webmvc-test`); test annotations moved to new packages
  (`org.springframework.boot.webmvc.test.autoconfigure.*`); `MockMvcTester` for
  AssertJ-style MVC tests.
- **RFC 9457 problem details** are built into Spring (`ProblemDetail`,
  `ResponseEntityExceptionHandler`), so no custom error framework is needed.
- **Liveness vs. readiness** mirrors M1-B's "running vs. healthy": alive does not
  mean ready for traffic.

Decisions:

- Kept the module names from `modules.md` rather than renaming to the brief's
  examples. The mapping is in [modules.md](../architecture/modules.md).
- Added a technical `platform` module for API plumbing, so `shared` stays free of
  web concerns.
- Bound the app to `127.0.0.1` because there is no authentication yet.
- Spring Boot 4.1.3 over the newer 4.2.0: a mature patch release, matched with
  Spring Modulith 2.1.3.

## Notes

_Add personal notes, links, and takeaways here._
