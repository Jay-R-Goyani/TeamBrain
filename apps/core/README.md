# TeamBrain core (`apps/core`)

The TeamBrain backend: a Spring Boot **modular monolith** with module boundaries enforced by
Spring Modulith ([ADR 0001](../../docs/adr/0001-modular-monolith.md)).

> **Status: end of Milestone 4 (v0.4).** Adds the indexing pipeline (Tika extraction, chunking,
> embeddings), permission-aware hybrid search, grounded answers with citations, conversations,
> feedback, the employee API and an evaluation runner. M3 status: Flyway schema; identity import and source identities;
> connector framework (incremental + reconcile, permission sync with quarantine, S3 content, Kafka
> events via outbox, scheduler, OAuth, webhooks); connectors for Kayzen, GitLab handbook, Google
> Drive, Confluence, Jira and Slack; **permission enforcement**: `principalsOf` (nested groups,
> source accounts and groups, Redis cache with event invalidation), `visibleDocuments` (ACL filter
> in SQL), `canRead` (late check with source re-verification); audit log; admin API behind
> Keycloak (`teambrain-admin`).

## Versions

| Component | Version |
|-----------|---------|
| Java (toolchain) | 25 |
| Spring Boot | 4.1.3 |
| Spring Modulith | 2.1.3 (built against Boot 4.1.3) |
| Flyway | 12.4 (Boot-managed) |
| Kafka client / Spring Kafka | 4.2.2 / 4.1.3 (Boot-managed; broker is 4.3.2) |
| AWS SDK v2 (S3) | 2.59.11, URL-connection HTTP client only |
| Testcontainers | 2.0.5 (Boot-managed) |
| Gradle (wrapper) | 9.9.3, distribution checksum pinned |

Versions are pinned in [`build.gradle.kts`](build.gradle.kts). Upgrade Spring Modulith together
with Spring Boot (2.1.x ↔ 4.1.x), and re-check `V3__event_publication.sql` against the Modulith
jar's schema when you do.

Dependencies: webmvc, actuator, validation, jdbc (`JdbcClient`, no JPA), flyway (+ postgres
module), kafka, data-redis (principal cache), oauth2-resource-server, `spring-modulith-starter-jdbc`
(event registry), `spring-modulith-events-kafka` (externalization), AWS S3 SDK. Tests: jqwik 1.10.2
(property-based leak suite; runs on the JUnit 6 platform).

## Prerequisites

- JDK 25. No Gradle install needed: use `./gradlew` (or the `make` targets).
- Docker: the infrastructure for running (`make infra-up`) and Testcontainers for tests.
- git: the handbook connector shells out to it.

## Build, test, run

From the repository root:

| Command | What it does |
|---------|--------------|
| `make app-build` | Compile (`-Werror`), run all tests, package `build/libs/core-0.1.0-SNAPSHOT.jar` |
| `make app-test` | All tests (needs Docker for Testcontainers) |
| `make app-modules` | Only the Spring Modulith boundary tests; diagrams → `build/spring-modulith-docs/` |
| `make app-run` | Run on `http://127.0.0.1:8080` against the local stack (`make infra-up` first) |
| `make app-check` | Smoke-test the running app |
| `make connectors-test` | Connector tests only (fake source APIs) |
| `make permissions-test` / `permissions-leak-test` / `permissions-performance-test` | Permission suites ([guide](../../docs/testing/security-testing.md)) |
| `make test-live-connectors` | Opt-in tests against real accounts |
| `make seed` | Generate Kayzen data, import users/groups (runs migrations), sync Keycloak, verify |
| `make ingest` | Register + sync the Kayzen and handbook connectors once, then exit |

`seed`/`ingest` start the app without its web server or scheduler (`--teambrain.task=...`), run
the task and exit, so they work while `make app-run` is running.

## Configuration

`src/main/resources/application.yaml` imports the repo-root **`.env`** (the same file Docker
Compose uses), so the app picks up database/Kafka/S3 ports and credentials without extra setup.
Tests ignore `.env` (`TEAMBRAIN_ENV_FILE=none`) and use Testcontainers instead.

| Property / env | Default | |
|----------------|---------|-|
| `SERVER_PORT` / `SERVER_ADDRESS` | 8080 / 127.0.0.1 | |
| `spring.datasource.*` ← `POSTGRES_*` | localhost:15432/teambrain | |
| `spring.kafka.bootstrap-servers` ← `KAFKA_HOST_PORT` | localhost:19092 | |
| `teambrain.storage.*` ← `SEAWEEDFS_*` | http://localhost:18333, bucket `teambrain-documents` | |
| `teambrain.secrets.key` / `key-id` ← `TEAMBRAIN_SECRETS_KEY(_ID)` | from `.env` | AES-256 key for connector credentials |
| `teambrain.connectors.default-sync-interval` ← `TEAMBRAIN_SYNC_INTERVAL` | PT5M | |
| `teambrain.connectors.scheduler.enabled` ← `TEAMBRAIN_SCHEDULER_ENABLED` | true | |
| `teambrain.connectors.scheduler.tick` | PT1M | |
| `teambrain.connectors.page-retries` / `retry-backoff` | 3 / PT2S | |
| `teambrain.connectors.scheduler.max-concurrent-syncs` | 4 | per instance; each sync holds a DB connection |
| `spring.data.redis.*` ← `REDIS_HOST`, `REDIS_HOST_PORT`, `REDIS_PASSWORD` | localhost:16379 | principal cache; 200 ms timeout |
| `teambrain.permissions.cache-enabled` ← `TEAMBRAIN_PERMISSION_CACHE` | true | |
| `teambrain.embeddings.provider/model/base-url/api-key` ← `TEAMBRAIN_EMBEDDINGS_*` | ollama / nomic-embed-text / localhost:11434 | `hashing` in tests, `none` = keyword only |
| `teambrain.answers.provider/model/base-url/api-key` ← `TEAMBRAIN_LLM_*` | ollama / qwen3-coder:30b / localhost:11434 | `extractive` = no model |
| `teambrain.indexing.worker-enabled` ← `TEAMBRAIN_INDEXING_WORKER` | true | background indexing/embedding |
| `teambrain.search.*` | see application.yaml | candidates, RRF k, weights, reranker, synonyms, rate limit |
| `teambrain.auth.user-clients` ← `TEAMBRAIN_USER_CLIENTS` | teambrain-web,teambrain-mcp (+ teambrain-dev in .env) | clients whose tokens may call the employee API |
| `teambrain.permissions.cache-ttl` / `redis-retry-after` | PT5M / PT5S | |
| `teambrain.permissions.max-staleness` | PT10M | older permissions are re-checked at the source |
| `teambrain.permissions.source-check-timeout` / `max-concurrent-source-checks` | PT0.2S / 32 | |
| `teambrain.kayzen.data-dir` ← `KAYZEN_DATA_DIR` | `../../kayzen/generated/kayzen-technology` | used by `ingest` |
| `teambrain.handbook.repo-path` ← `HANDBOOK_REPO_PATH` | `../../.data/gitlab-handbook` | used by `ingest` |
| `spring.security.oauth2.resourceserver.jwt.issuer-uri` ← `KEYCLOAK_ISSUER` | `http://localhost:18080/realms/teambrain` | admin API tokens |
| `teambrain.connectors.endpoints.*` | real Google/Atlassian/Slack URLs | tests point these at fakes |
| `TEAMBRAIN_OAUTH_REDIRECT_URI` | `http://localhost:8080/api/v1/oauth/callback` | must match the OAuth apps |
| `SPRING_PROFILES_ACTIVE` | `local` | `local` only raises `com.teambrain` logging to DEBUG |

## Endpoints

| Method + path | |
|---------------|-|
| `GET /api/v1/ping` | Foundation/verification endpoint |
| `GET /actuator/health`, `/liveness`, `/readiness` | Status only, no details |
| `/api/v1/admin/connectors/**` | Connector admin (create, patch, secrets, test, authorize, sync, reconcile, runs, delete); needs a token with role `teambrain-admin` |
| `/api/v1/admin/identities/**` | Source identities and manual mapping (same role) |
| `/api/v1/workspace/**` | A company's own administration: overview, integrations catalog, connect/sync/authorize/disconnect sources, people and groups ([docs/api](../../docs/api/README.md#workspace-administration)). Role `teambrain-workspace-admin` + an active user; the workspace is always the token's tenant |
| `/api/v1/me`, `/api/v1/search/**`, `/api/v1/documents/{id}`, `/api/v1/answers/**`, `/api/v1/conversations/**` | Employee API ([docs/api](../../docs/api/README.md)); tenant and user from the token (`tenant` claim, `sub`, `azp` ∈ `teambrain.auth.user-clients`) |
| `/v3/api-docs`, `/swagger-ui.html` | OpenAPI contract (employee API only; `TEAMBRAIN_API_DOCS=false` turns it off) |
| `/api/v1/admin/indexing/{status,reindex,retry}` | Indexing status and control (role `teambrain-admin`) |
| `/api/v1/admin/permissions/**` | Principals + cache state, visible documents, decisions, document ACL metadata, source refresh, group members, freshness status (same role; never content) |
| `PUT /api/v1/admin/users/{id}/status?tenant=`, `GET /api/v1/admin/audit?tenant=` | Disable/enable a user; audit log (same role) |
| `GET /api/v1/oauth/callback` | OAuth redirect target (verified by single-use state) |
| `POST /api/v1/webhooks/{connectorId}` | Slack / Jira / Confluence webhooks (verified by signature) |

Anything else needs an authenticated token. JWTs are validated against
`KEYCLOAK_ISSUER` (default `http://localhost:18080/realms/teambrain`); realm roles come from
`realm_access.roles`.

Only `health` is exposed under `/actuator`. Errors are RFC 9457 problem details; unexpected
errors return a generic 500 with an `errorId`, never the exception text. Full admin API
contract: [docs/architecture/connectors.md](../../docs/architecture/connectors.md#admin-api).

## Modules

Every direct sub-package of `com.teambrain` is a Spring Modulith module with declared
`allowedDependencies` ([modules.md](../../docs/architecture/modules.md)):

| Module | Contents |
|--------|-------|
| `platform` | API base path, ping, error handling |
| `shared` | `Clock` bean, `ModelHttp` (model provider HTTP with retries), `RateLimiter` (Redis) |
| `identity` | `Tenants`, `IdentityImport` (idempotent users/groups/memberships import) |
| `permissions` | `Principal`, `Acl`, `AccessPrincipals` (+ Redis cache), `AccessPolicy` |
| `documents` | `Documents` (version-guarded writes), `DocumentAccess`, `DocumentSearch` (the only permission-filtered reads), `ObjectStore` (S3), `DocumentChanged`; `documents::indexing` (`ChunkStore`, `IndexingSource`) |
| `connectors` | SPI, `SyncEngine`, `ConnectorService`, scheduler, advisory locks, secret encryption; Kayzen, handbook, Google Drive, Confluence, Jira and Slack connectors, OAuth, webhooks |
| `admin` | Connector, identity, permission-debugging, audit and indexing admin API; `seed`/`ingest` dev tasks |
| `audit` | `AuditLog` (security-relevant changes) |
| `indexing` | queue, Tika extraction, chunker, embeddings, workers |
| `search` | hybrid search, reranking, snippets, preview, suggestions, search API |
| `answers` | grounded answers, citations, conversations, feedback, answer API |
| `people`, `agents` | declared, empty |

Design details: [database](../../docs/architecture/database.md),
[connectors](../../docs/architecture/connectors.md).

## Tests

`make app-test` runs 332 tests: unit tests plus integration tests against real Postgres
(pgvector image), Kafka and SeaweedFS started by Testcontainers (`TestInfrastructure`). Use `@IntegrationTest` for a full context.

| Test | Covers |
|------|--------|
| `SchemaMigrationTests` | Migration order, tables, constraints, tenant isolation |
| `DocumentsVersionGuardTests` | Create/update/unchanged/stale, out-of-order versions, ACL-only change, delete/tombstone/restore, cross-tenant ACL |
| `KafkaExternalizationTests` | Events reach `connector.changes` with the right key/payload; outbox rows completed |
| `SyncEngineTests` | Paging, cursor save/resume, retries (limited), non-retryable failure, rejected docs, no-op runs, secrets masked in errors, one-sync-at-a-time, scheduler |
| `ConnectorLocksTests` | Advisory lock refuses a second holder, including another DB session |
| `ConnectorAdminApiTests` | HTTP contract: 201/400/404/409/202, no secret values in responses |
| `KayzenConnectorTests` / `HandbookConnectorTests` | Real connectors against fixture data / temporary git repos |
| `IdentityImportTests` | Idempotent import, membership removal, atomic failure, cross-tenant id |
| `AclTests`, `SecretCipherTests` | Units |
| `permissions.*` (`PrincipalTests`, `AccessPolicyTests`, `PrincipalResolutionTests`, `IdentityAccessTests`, `PrincipalCacheTests`, `DocumentAccessTests`, `PermissionArchitectureTests`) | Principals, rules, nested groups and cycles, identity mapping, cache and invalidation, early filter vs late check, no read path around the gate |
| `PermissionLeakPropertyTests` (jqwik) + `PermissionOracle` | Randomized worlds vs an independent oracle, ≥ 10,000 checks, 0 leaks required |
| `KayzenTruthOracleTests` | Every Kayzen user × object vs the generator's `truth.json` (needs `make kayzen-generate`; required in CI) |
| `SourcePermissionCheckTests`, `RevocationFreshnessTests` | Real Drive/Slack connectors' source checks; measured revocation latency |
| `PermissionAdminApiTests` | Debug endpoints: admin only, tenant-scoped, no content |
| `PrincipalPerformanceTests` (tag `performance`, `make permissions-performance-test`) | Latency report |
| `ModularityTests`, `ModuleBoundaryEnforcementTests` | Module boundaries (and that violations are caught) |
| `HealthEndpointTests`, `PingEndpointTests`, `ApiExceptionHandlerTests` | API foundation |

The containers start once per test JVM (about 10 s) and are removed by Testcontainers when
it exits; a full run takes about 20 s once images are pulled.
