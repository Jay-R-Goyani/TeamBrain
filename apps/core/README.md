# TeamBrain core (`apps/core`)

The TeamBrain backend: a Spring Boot **modular monolith** with module boundaries
enforced by Spring Modulith ([ADR 0001](../../docs/adr/0001-modular-monolith.md)).

> **Status: M1-C foundation.** The application starts, serves a verification
> endpoint and health checks, and enforces module boundaries. It has **no business
> functionality, no authentication, and no connection to PostgreSQL, Redis, Kafka,
> or SeaweedFS** yet. Those arrive in later milestones.

## Versions

| Component | Version |
|-----------|---------|
| Java (toolchain) | 25 |
| Spring Boot | 4.1.3 |
| Spring Modulith | 2.1.3 (built against Spring Boot 4.1.3) |
| Gradle (wrapper) | 9.9.3, distribution checksum pinned in `gradle/wrapper/gradle-wrapper.properties` |

Versions are pinned in [`build.gradle.kts`](build.gradle.kts). When upgrading
Spring Boot, upgrade Spring Modulith to the release line built for that Boot
version.

Runtime dependencies are deliberately minimal: `spring-boot-starter-webmvc`,
`spring-boot-starter-actuator`, `spring-modulith-api` (annotations only).

## Prerequisites

- **JDK 25** on `PATH` or `JAVA_HOME`. Gradle's toolchain check fails with a clear
  message if it is missing. Automatic JDK download is not configured.
- **No Gradle installation needed.** Use the wrapper (`./gradlew`), which downloads
  the pinned Gradle version and verifies its checksum.

## Build, test, run

From the repository root (recommended):

| Command | What it does |
|---------|--------------|
| `make app-build` | Compile (warnings are errors), run all tests, package `build/libs/core-0.1.0-SNAPSHOT.jar` |
| `make app-test` | Run all tests, including Spring Modulith verification |
| `make app-modules` | Run only the module-boundary tests and write diagrams to `build/spring-modulith-docs/` |
| `make app-run` | Start the app on `http://127.0.0.1:8080` (Ctrl+C to stop) |
| `make app-check` | Smoke-check the **running** app: PASS/FAIL per endpoint, non-zero exit on failure |

The same, directly with Gradle from `apps/core/`:

```sh
./gradlew build        # compile + test + package
./gradlew test         # tests only
./gradlew bootRun      # run
java -jar build/libs/core-0.1.0-SNAPSHOT.jar   # run the packaged jar
```

Test reports: `build/reports/tests/test/index.html`.

## Endpoints

| Method + path | Purpose | Response |
|---------------|---------|----------|
| `GET /api/v1/ping` | **Foundation/verification endpoint.** Confirms the API layer is up and routing. Not a business API, not a health check | `200 {"status":"ok","application":"teambrain-core"}` |
| `GET /actuator/health` | Overall health: status only | `200 {"status":"UP","groups":["liveness","readiness"]}` |
| `GET /actuator/health/liveness` | Is the process alive? (restart if not) | `200 {"status":"UP"}` |
| `GET /actuator/health/readiness` | Is it ready to receive traffic? | `200 {"status":"UP"}` |

- All future business APIs live under **`/api/v1`** (`com.teambrain.platform.ApiPaths.V1`).
- **Only `health` is exposed** under `/actuator`. `env`, `configprops`, `beans`,
  `heapdump`, `loggers`, `metrics`, `info`, etc. return 404 (tested).
- Health never shows component names or details, so nothing about configuration,
  hosts, or credentials can leak through it.
- Liveness and readiness are already enabled. They cost nothing now, and they
  separate "process running" from "ready for traffic" for when the app joins the
  Compose stack or a container platform.

Try it:

```sh
curl -i http://127.0.0.1:8080/api/v1/ping
curl -i http://127.0.0.1:8080/actuator/health
```

## Error responses

Errors from controllers use **RFC 9457 problem details**
(`Content-Type: application/problem+json`):

```json
{
  "detail": "Method 'POST' is not supported.",
  "instance": "/api/v1/ping",
  "status": 405,
  "title": "Method Not Allowed"
}
```

(`type` is omitted when it is the default `about:blank`.)

| Situation | Status |
|-----------|--------|
| Unknown path | 404 |
| Wrong HTTP method | 405 (with `Allow` header) |
| Malformed request, unsupported media type, ... | 400 / 415 / ... (Spring MVC defaults) |
| Any unexpected exception | 500, generic `detail`, plus an `errorId` |

For 500s, the exception message and stack trace are **never** returned. They are
logged with the same `errorId` that the client receives, so a report can be matched
to the log line. Spring Boot's fallback `/error` response is also configured never to
include stack traces, messages, or exception names.

Implementation: `com.teambrain.platform.internal.ApiExceptionHandler`, a single
`@RestControllerAdvice` extending Spring's `ResponseEntityExceptionHandler`. There is
no custom exception hierarchy; add one only when real APIs need it.

## Configuration

Files are in `src/main/resources/`:

| File | Contents |
|------|----------|
| `application.yaml` | Base config for every profile: name, port, bind address, error output, actuator, logging |
| `application-local.yaml` | `local` profile (the default): DEBUG logging for `com.teambrain` |

Environment variables:

| Variable | Default | Purpose |
|----------|---------|---------|
| `SERVER_PORT` | `8080` | HTTP port |
| `SERVER_ADDRESS` | `127.0.0.1` | Bind address. Loopback only, because there is **no authentication yet** |
| `SPRING_PROFILES_ACTIVE` | *(unset → `local`)* | Active profiles. Deployed environments must set this explicitly |

Any Spring property can be overridden the standard Spring Boot way, for example
`LOGGING_LEVEL_COM_TEAMBRAIN=TRACE`.

No datasource, Redis, Kafka, or object-storage settings exist yet. The local
infrastructure from M1-B is not used by the app in this milestone.

## Package and module structure

```
com.teambrain
├── TeamBrainApplication          entry point
├── platform/                     module: API foundation (implemented)
│   ├── ApiPaths                  public API: /api/v1 base path
│   └── internal/                 internal: PingController, ApiExceptionHandler
├── shared/ identity/ permissions/ documents/ connectors/ indexing/
└── search/ answers/ people/ agents/ audit/ admin/
                                  modules declared, no code yet
```

Each module's `package-info.java` documents its responsibility and declares its
`allowedDependencies`. The full table, the dependency rules, and how they are
enforced are in
[docs/architecture/modules.md](../../docs/architecture/modules.md).

### Adding code to a module

- Put the module's **public API** (types other modules may use) in the module's
  top-level package. Put everything else in sub-packages (e.g. `internal`), and
  keep classes package-private where possible.
- If a module needs a new dependency, add it to `allowedDependencies` in its
  `package-info.java`, and justify it in review (or an ADR if it changes the
  architecture). Run `make app-modules`.
- REST controllers map under `ApiPaths.V1`.

## Tests

| Test | Covers |
|------|--------|
| `TeamBrainApplicationTests` | Application context starts |
| `platform.internal.PingEndpointTests` | Ping returns 200 JSON; 405 and 404 return problem details |
| `HealthEndpointTests` | Health, liveness, and readiness are UP with no details; 10 sensitive actuator endpoints return 404 |
| `platform.internal.ApiExceptionHandlerTests` | Unexpected exceptions → generic 500 problem detail with `errorId`; no message, class name, or stack trace leaked |
| `ModularityTests` | Spring Modulith `verify()`, expected module set, diagram generation |
| `ModuleBoundaryEnforcementTests` | Fixtures prove internal access, undeclared dependencies, and cycles are rejected |
