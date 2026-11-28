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

## M1-D…J: data, identity and connectors (2026-11-28)

Concepts:

- **Flyway**: numbered, immutable migrations. A mistake in an applied migration (V5's
  single-column connector FK) is fixed by a *new* migration (V6), never by editing V5.
- **Tenant isolation in the schema**: composite `(id, tenant_id)` foreign keys make
  cross-tenant links impossible at the database level, not just in application code.
- **Keycloak / OIDC**: realm = tenant of users; client = an app that asks for tokens (public +
  PKCE for browsers); group membership can be put in the token as a `groups` claim. Keeping
  Keycloak's user id equal to our `app_user.id` makes token → user mapping trivial.
- **Deterministic data**: one seeded RNG, pinned Faker, a fixed reference date and UUIDv5 ids
  give byte-identical datasets, which makes `truth.json` usable as a test oracle.
- **Connector SPI + cursor sync**: connectors only fetch and translate; the engine owns
  storage, retries, cursor persistence and locking. Saving the cursor after each page means a
  crash replays at most one page.
- **Idempotency via version guards**: "apply only if strictly newer" makes replays,
  out-of-order pages and duplicate deliveries harmless; tombstones stop old creates from
  resurrecting deleted documents.
- **ACLs travel with content**: principals (`t:`/`g:`/`u:`) stored per document; groups stay
  unexpanded so nested membership is resolved at query time (M2).
- **Object storage**: version-specific keys mean a new version never overwrites an old one.
- **Outbox**: Spring Modulith stores the event in the same transaction as the data change and
  sends it to Kafka after commit, so no change is lost between "saved" and "announced".
- **Kafka keys**: same key → same partition → per-document ordering.
- **Distributed locking**: Postgres advisory locks are free with the database and die with the
  session; but with a connection pool, "close" doesn't end the session, so a failed unlock must
  abort the physical connection.
- **Testcontainers**: real Postgres/Kafka/S3 in tests. Container lifecycle matters: tying shared
  containers to the first Spring context made every later context hang for 30 s at shutdown.
- **CI**: the same build and tests as `make test`, no network-dependent tests, no sleeps.

Decisions: [ADR 0002](../adr/0002-connector-sync-model.md) (sync model, JDBC over JPA,
advisory locks over ShedLock).

## M2: real connectors (2026-11-28)

- **OAuth 2.0 / delegated access**: the user grants the app a scoped, revocable token; the app never
  sees a password. Authorization code + refresh token; `state` stops CSRF (stored hashed, single use).
- **Least privilege** differs per API: Drive needs `drive.readonly` to see both content and sharing;
  Jira security levels need an admin-level scope, so without it we quarantine instead of guessing.
- **Incremental sync**: change tokens (Drive), `updated`/`lastmodified` windows with a look-back
  (Jira/Confluence dates are minute precision in the user's time zone), history `oldest` (Slack).
- **Webhooks are hints**: verify (HMAC, replay window), dedupe, store ids, re-read the source.
- **Reconciliation**: the only way to see what disappeared; mark everything seen in a run, sweep the
  rest, and never sweep after a failed pass.
- **Rate limits**: honour Retry-After, jitter the rest, retry one page instead of the run.
- **Identity mapping**: by stable id or a *verified* email only; never by name; lock manual choices.
- **ACLs and inheritance**: an OR-only ACL can't express "space AND restriction"; expanding groups and
  intersecting is safe because anything unknown can only shrink the result.
- **Permission changes without new versions**: track the ACL by observation time.
- **Tombstones and idempotency**: unknown-version deletions apply on top of what's stored.
- **Testing what can't be called**: fake APIs built from the vendors' OpenAPI specs, plus mutation
  testing to prove the permission tests actually fail when the rules break.

Decision: [ADR 0003](../adr/0003-source-permissions-and-admin-auth.md).

M3 concepts (principals, nested groups, recursive SQL, caching, oracles, property tests): [m3-permissions.md](m3-permissions.md).

## Notes

_Add personal notes, links, and takeaways here._
