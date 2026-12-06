# Deploying TeamBrain (staging and single-host production)

TeamBrain ships as two container images and a Compose stack that runs them with everything they
need on one host. This is the supported deployment for staging and for a first production
installation. It is a deliberate choice, not a placeholder: the app is a modular monolith, its state
lives in PostgreSQL, and a single host with backups covers the expected load (see
[Scaling](#scaling) for when to move on).

| Image | Built from | Listens | Notes |
|---|---|---|---|
| `teambrain/core` | `apps/core/Dockerfile` | 8080 API, 8081 management | Java 25, non-root, profile `prod`, layered jar |
| `teambrain/web` | `apps/web/Dockerfile` | 8080 | nginx (unprivileged): the SPA, `/api` proxied to core, security headers |

```
browser ──https──▶ Caddy (TLS, :443) ──▶ web (nginx :8080) ──/api──▶ core (:8080)
                        │                                              │ :8081 health, metrics (internal only)
                        └──https auth domain──▶ Keycloak (:8080)        ├─▶ PostgreSQL + pgvector (TeamBrain and Keycloak databases)
                                                                       ├─▶ Redis (permission cache, rate limits; optional)
                                                                       ├─▶ Kafka (document change events)
                                                                       ├─▶ SeaweedFS (S3: original documents)
                                                                       └─▶ model endpoints (Ollama or OpenAI-compatible)
```

Files: [`infra/deploy/docker-compose.yml`](../../infra/deploy/docker-compose.yml),
[`infra/deploy/.env.example`](../../infra/deploy/.env.example),
[`infra/deploy/Caddyfile`](../../infra/deploy/Caddyfile), scripts in
[`infra/deploy/scripts/`](../../infra/deploy/scripts).

## Requirements

- A Linux host (or Docker Desktop for a rehearsal) with Docker Engine 25+ and Compose v2.
- Sizing for staging with the demo data (about 2,200 documents): 4 vCPU, 12 GB RAM, 40 GB disk.
  The containers' memory limits add up to about 8.5 GB; the rest is page cache for PostgreSQL.
- Two DNS names pointing at the host, e.g. `teambrain.example.com` and `auth.example.com`, and
  ports 80/443 reachable (Let's Encrypt HTTP-01).
- Models: an embeddings endpoint producing **768-dimensional** vectors (the `chunk.embedding`
  column; `nomic-embed-text` on Ollama, or an OpenAI-compatible endpoint with a 768-d model) and a
  chat model. A local 30B model needs a GPU host; staging can point at a hosted OpenAI-compatible
  endpoint instead (`TEAMBRAIN_LLM_PROVIDER=openai`).

## Configuration

Everything comes from `infra/deploy/.env` (git-ignored). Copy the example and fill in every `CHANGE`:

```sh
cp infra/deploy/.env.example infra/deploy/.env
openssl rand -base64 32        # TEAMBRAIN_SECRETS_KEY (connector credentials, AES-256)
openssl rand -hex 24           # each password
docker run --rm --entrypoint /opt/kafka/bin/kafka-storage.sh apache/kafka:4.3.2 random-uuid   # KAFKA_CLUSTER_ID
```

| Variable | Purpose |
|---|---|
| `TEAMBRAIN_DOMAIN`, `AUTH_DOMAIN` | public hostnames of the app and of Keycloak |
| `TLS_ISSUER` | an e-mail address (Let's Encrypt) or `internal` (Caddy's own CA, rehearsals only) |
| `HTTP_PORT`, `HTTPS_PORT`, `PUBLIC_PORT_SUFFIX` | published ports; the suffix (`:8443`) when HTTPS isn't on 443 |
| `POSTGRES_*`, `REDIS_PASSWORD`, `S3_*`, `KAFKA_CLUSTER_ID` | infrastructure credentials |
| `KC_BOOTSTRAP_ADMIN_*`, `KEYCLOAK_ADMIN_PORT` | Keycloak's first admin; its console is only on `127.0.0.1:KEYCLOAK_ADMIN_PORT` |
| `TEAMBRAIN_SECRETS_KEY_ID`, `TEAMBRAIN_SECRETS_KEY`, `TEAMBRAIN_SECRETS_PREVIOUS_KEYS` | connector credential encryption and [rotation](#rotating-the-connector-credential-key) |
| `TEAMBRAIN_EMBEDDINGS_*`, `TEAMBRAIN_LLM_*` | model providers (`ollama`, `openai`), endpoints, models, API keys |
| `TEAMBRAIN_LLM_MAX_CONCURRENCY` | model calls in flight per core instance (others wait up to 20 s, then get HTTP 429) |
| `KAYZEN_DATA_HOST_DIR` | the synthetic demo dataset, mounted read-only (staging demo only) |
| `EXTRA_CA_CERT` | build-time only: PEM of a TLS-inspecting proxy's CA (see [Building images](#building-images)) |

The core container runs with `SPRING_PROFILES_ACTIVE=prod`
([`application-prod.yaml`](../../apps/core/src/main/resources/application-prod.yaml)): JSON logs,
graceful shutdown, API docs off, forwarded headers trusted, health and Prometheus metrics on the
separate management port 8081.

**The app refuses to start** with development settings in any profile other than `local`
(`ProductionGuard`): an empty or the published development `TEAMBRAIN_SECRETS_KEY`, empty or
`change-me` database/Redis/S3 passwords, the password-grant client `teambrain-dev` in
`TEAMBRAIN_USER_CLIENTS`, the test-only `hashing` embeddings, or an action mode other than
`simulated`. The error names the setting, never its value.

### Identity (Keycloak)

The realm is imported on first start from
[`infra/keycloak/teambrain-realm.json`](../../infra/keycloak/teambrain-realm.json). Its web client
(`teambrain-web`: public, PKCE S256, no direct grants) gets the redirect URI
`https://TEAMBRAIN_DOMAIN/*` from the `TEAMBRAIN_WEB_ORIGIN` placeholder. Brute-force protection is
on, access tokens live 5 minutes, and the web app renews them silently.

The API validates tokens against `KEYCLOAK_ISSUER` (`https://AUTH_DOMAIN/realms/teambrain`) and
fetches signing keys inside the network. It accepts user tokens only from clients listed in
`TEAMBRAIN_USER_CLIENTS` (`teambrain-web`, and `teambrain-mcp` for the
[MCP server](../../apps/mcp-server/README.md)'s device sign-in), and platform-admin calls only from
`TEAMBRAIN_ADMIN_CLIENTS` (default `teambrain-admin-cli`, a confidential service client).
The optional sensitive-data worker (`--profile workers`, [README](../../workers/sensitive-data/README.md))
calls the internal API with client `teambrain-worker` (`TEAMBRAIN_WORKER_CLIENTS`); set
`TEAMBRAIN_WORKER_CLIENT_SECRET` before `seed-demo.sh` so the client is created.

Users and groups: from your identity source, or for the demo from `seed-demo.sh` (below). A user
needs the `tenant` attribute (their workspace slug); workspace admins get the realm role
`teambrain-workspace-admin`.

### Connectors (OAuth)

Register these callback URLs with each provider you connect:

| Provider | Redirect URI |
|---|---|
| Google (Drive) | `https://TEAMBRAIN_DOMAIN/api/v1/oauth/callback` |
| Atlassian (Confluence, Jira) | `https://TEAMBRAIN_DOMAIN/api/v1/oauth/callback` |
| Slack | `https://TEAMBRAIN_DOMAIN/api/v1/oauth/callback` |

Webhooks (Slack events, Atlassian webhooks) go to `https://TEAMBRAIN_DOMAIN/api/v1/webhooks/...`,
signed (HMAC) and capped at 1 MB. Atlassian sites must be `https://<name>.atlassian.net`
(`teambrain.connectors.allowed-site-suffixes`). See [docs/connectors](../connectors/README.md).

## Building images

```sh
docker compose -f infra/deploy/docker-compose.yml --env-file infra/deploy/.env build
```

Both builds are multi-stage and reproducible from the repository alone (Gradle and npm lockfiles).
Behind a TLS-inspecting corporate proxy (Netskope, Zscaler) the builds can't verify downloads; pass
the proxy's CA for the build only. It is mounted as a BuildKit secret and never stored in an image:

```sh
security find-certificate -a -c "<proxy CA name>" -p > /tmp/proxy-ca.pem     # macOS keychain
EXTRA_CA_CERT=/tmp/proxy-ca.pem docker compose -f infra/deploy/docker-compose.yml --env-file infra/deploy/.env build
```

To push to a registry: set `TEAMBRAIN_IMAGE_PREFIX=registry.example.com/teambrain` and
`TEAMBRAIN_VERSION=<git sha>`, build, then `docker compose ... push core web`.

## Starting, checking, stopping

```sh
docker compose -f infra/deploy/docker-compose.yml --env-file infra/deploy/.env up -d --wait
./infra/deploy/scripts/smoke.sh          # TLS, headers, API, sign-in discovery, health, metrics
docker compose -f infra/deploy/docker-compose.yml --env-file infra/deploy/.env ps
docker compose -f infra/deploy/docker-compose.yml --env-file infra/deploy/.env down     # data is kept in named volumes
```

Startup order is enforced by health checks: PostgreSQL, Redis, Kafka, SeaweedFS and Keycloak, then
core (Flyway migrates on start; readiness `UP` on 8081), then web, then Caddy. `stop` sends SIGTERM;
core finishes in-flight requests and streamed answers for up to 30 s (`stop_grace_period: 40s`).

### Demo data (staging)

```sh
make kayzen-generate kayzen-venv                 # the synthetic Kayzen Technology dataset
# optional, demo staging only: TEAMBRAIN_DEMO_PASSWORD=<password> in infra/deploy/.env
./infra/deploy/scripts/seed-demo.sh              # users/groups (TeamBrain + Keycloak), then one sync
```

The script is idempotent; running it again resets the demo content to the generated dataset.
Indexing, embeddings and the knowledge graph then run in the background (a few minutes for the demo
with a local embedding model; watch Admin → Overview).

## Rotating the connector credential key

1. Generate a new key; set `TEAMBRAIN_SECRETS_KEY_ID=<new id>`, `TEAMBRAIN_SECRETS_KEY=<new key>`,
   and `TEAMBRAIN_SECRETS_PREVIOUS_KEYS=<old id>=<old key>`.
2. Restart core. Stored credentials still decrypt with the old key and are re-encrypted with the new
   one the next time they're read (every sync reads them).
3. When every connector has synced (`SELECT key_id, count(*) FROM connector_secret GROUP BY 1`
   shows only the new id), remove the previous key and restart.

## Upgrades and rollback

- **Upgrade:** build or pull the new images, take a backup (`scripts/backup.sh`), then
  `docker compose ... up -d --wait core web`. Flyway applies new migrations on start; they are
  additive (new tables, columns with defaults, indexes) and run once.
- **Rollback of the app:** start the previous image tag. Migrations are forward-only and additive
  (the rule for TeamBrain migrations), and Flyway ignores migrations newer than the app it runs
  in, so the previous version starts against the newer schema. If a release must be undone
  together with its data changes, restore the backup taken before it.
- Never edit an applied migration; add a new one.

## Scaling

One core instance handles the demo comfortably (see [measured results](../results.md#search-latency-and-throughput)
for latencies); the constraint is the chat model, not the app. In order of need:

1. Point the models at a faster or hosted endpoint; raise `TEAMBRAIN_LLM_MAX_CONCURRENCY` with it.
2. Move PostgreSQL to a managed instance (pgvector 0.8+, PostgreSQL 17) with backups and a
   replica; set `DATABASE_URL`/`POSTGRES_HOST`.
3. Run several core replicas behind the proxy. This is supported: connector syncs, the indexing
   queue and graph extraction coordinate through PostgreSQL (advisory locks, `SKIP LOCKED` claims),
   and cancellation of agent runs goes through the database. Per-instance limits (model
   concurrency, agent runs per user) then apply per replica.
4. Managed Kafka/Redis/S3 replace the single-node containers without code changes.

Kubernetes isn't needed for this; adopt it when an organisation already runs it.

## Production checklist

- [ ] Real domains, `TLS_ISSUER` = an e-mail address, HTTPS only (Caddy redirects HTTP).
- [ ] Every secret generated, stored in a secret manager, and passed via the env file or the
      orchestrator's secret mechanism; no `change-me` values (the app checks).
- [ ] `TEAMBRAIN_USER_CLIENTS=teambrain-web,teambrain-mcp` (drop `teambrain-mcp` if you don't offer the MCP server); no `teambrain-dev` client in the production realm.
- [ ] Keycloak admin console reachable only from the host/VPN (`127.0.0.1:KEYCLOAK_ADMIN_PORT`).
- [ ] Management port 8081 (metrics, health) not published; scraped from inside the network.
- [ ] Model endpoints configured; embeddings are 768-dimensional.
- [ ] Backups scheduled and a restore rehearsed ([backup and recovery](backup-and-recovery.md)).
- [ ] Alerts on the metrics in [monitoring](monitoring.md).
- [ ] OAuth callback URLs registered with each provider; webhook signing secrets set.
- [ ] Demo data and `TEAMBRAIN_DEMO_PASSWORD` absent.
