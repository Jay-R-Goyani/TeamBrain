# Local development

Everything runs on one machine: Docker for the infrastructure, the JDK for the core API, Node for
the web app, Ollama for local models.

## Prerequisites

| Tool | Version | For |
|------|---------|-----|
| Docker (Desktop or Engine + Compose v2) | recent | PostgreSQL/pgvector, Redis, Kafka, SeaweedFS, Keycloak; Testcontainers |
| JDK | 25 | `apps/core` (Gradle wrapper included) |
| Python | 3.10+ | Kayzen data generator |
| Node.js | 24 (22+ works) | `apps/web` |
| Ollama | recent | embeddings and answers (optional: see "without models") |

```sh
ollama pull nomic-embed-text            # embeddings (≈270 MB)
ollama pull qwen3-coder:30b              # or any chat model; set TEAMBRAIN_LLM_MODEL
```

## First run

```sh
cp .env.example .env                     # set the change-me values (TEAMBRAIN_DEMO_PASSWORD for web sign-in)
make up                                  # infrastructure, waits until healthy
make seed                                # Kayzen users/groups in Postgres + Keycloak (demo passwords, tenant claim)
make ingest                              # Kayzen sample documents (INCLUDE_HANDBOOK=true also adds a cloned GitLab handbook)
make app-run                             # API on 127.0.0.1:8080; indexes and embeds in the background
make web-install && make web-dev         # http://localhost:5173
```

Admins: `make seed` gives one person per sample workspace the `teambrain-workspace-admin` role
(printed by `make seed`; Kayzen: `aarush.nath@kayzen.tech`, Head of Operations). They see an Admin area
for connections, sync status and people.

Sign in at http://localhost:5173 as any Kayzen user (e.g. `aditya.shanker@kayzen.tech`, HR; `aadi.naik@kayzen.tech`,
engineering) with `TEAMBRAIN_DEMO_PASSWORD`. Indexing status:
`curl -s -H "Authorization: Bearer $(make -s admin-token)" 'localhost:8080/api/v1/admin/indexing/status?tenant=kayzen'`.
On a laptop, text indexing of the 6,200 Kayzen + handbook documents took about a minute; embedding
61,000 chunks with nomic-embed-text takes several minutes (search works keyword-only meanwhile).

## A second tenant (cross-tenant testing)

The Kayzen generator can produce another company; seeding and syncing it go through the same code
as Kayzen:

```sh
cd kayzen && .venv/bin/python -m kayzen_gen generate --seed 7 --users 30 --objects 200 \
  --tenant globex --company "Globex Test" --domain globex.test --out generated/globex-test --overwrite && cd ..
set -a; . ./.env; set +a; cd apps/core
java -jar build/libs/core-0.1.0-SNAPSHOT.jar --spring.main.web-application-type=none \
  --teambrain.connectors.scheduler.enabled=false --teambrain.indexing.worker-enabled=false \
  --teambrain.kayzen.data-dir=$PWD/../../kayzen/generated/globex-test --teambrain.task=seed
cd ../../kayzen && .venv/bin/python -m kayzen_gen keycloak-sync --data generated/globex-test && cd ../apps/core
java -jar build/libs/core-0.1.0-SNAPSHOT.jar --spring.main.web-application-type=none \
  --teambrain.connectors.scheduler.enabled=false --teambrain.indexing.worker-enabled=false \
  --teambrain.kayzen.data-dir=$PWD/../../kayzen/generated/globex-test \
  --teambrain.task=ingest
```

Sign in as e.g. `ekiya.dora@globex.test` (same demo password). `make e2e` runs the cross-tenant
browser test when `TB_E2E_OTHER_TENANT_USER` is set to such a user. Known limitation: Keycloak
groups aren't namespaced per tenant, so both companies' "Engineering" etc. are one Keycloak group.
TeamBrain doesn't use Keycloak groups for access (it uses its own per-tenant groups), so this only
affects what the Keycloak console shows.

## Without models

```sh
TEAMBRAIN_EMBEDDINGS_PROVIDER=none TEAMBRAIN_LLM_PROVIDER=extractive make app-run
```

Search runs keyword-only; answers quote the best-matching sentences (no generation). Hosted
models: `TEAMBRAIN_EMBEDDINGS_PROVIDER=openai`, `TEAMBRAIN_EMBEDDINGS_URL`, `TEAMBRAIN_EMBEDDINGS_API_KEY`
(dimensions must be 768 or a new migration is needed), `TEAMBRAIN_LLM_PROVIDER=openai`,
`TEAMBRAIN_LLM_URL`, `TEAMBRAIN_LLM_MODEL`, `TEAMBRAIN_LLM_API_KEY`.

## Commands

| Command | |
|---------|-|
| `make test` | Java (incl. Testcontainers), Python, web unit tests |
| `make indexing-test`, `make search-test`, `make answer-test`, `make graph-test`, `make agent-test`, `make permissions-test` | one area |
| `make evaluation` / `make evaluation-live` | evaluation report (deterministic / local models) |
| `make search-performance-test`, `make permissions-performance-test` | latency reports |
| `make web-build`, `make web-test`, `make e2e` | web app |
| `make reindex TENANT=kayzen` | re-index a tenant in the running app |
| `make user-token USER_EMAIL=…`, `make admin-token` | tokens for curl |
| `make infra-check`, `make app-check` | health checks |

Agents: every chat message runs through `/api/v1/agent/tasks/stream`; proposed actions execute in
simulated mode only (`TEAMBRAIN_ACTION_MODE=simulated`, the only value accepted). Limits are
`teambrain.agents.*` in `application.yaml`.

Troubleshooting: [runbooks/search-and-answers.md](../runbooks/search-and-answers.md),
[runbooks/agents.md](../runbooks/agents.md).
