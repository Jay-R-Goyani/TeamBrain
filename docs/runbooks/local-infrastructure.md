# Runbook: Local Infrastructure (Docker Compose)

Operating the TeamBrain local development stack: PostgreSQL (pgvector), Redis,
Kafka, SeaweedFS and Keycloak. Introduced in M1-B; Keycloak added in M1-F.

> **Development only.** Single node per service, no TLS, placeholder credentials,
> ports bound to `127.0.0.1`. This setup is not production-ready and must not be
> used as a template for production.

All commands run from the **repository root**.

- [Prerequisites](#prerequisites)
- [First-time setup](#first-time-setup)
- [Daily use](#daily-use)
- [Running vs. healthy](#running-vs-healthy)
- [Ports and connection details](#ports-and-connection-details)
- [Verifying each service manually](#verifying-each-service-manually)
- [Volumes and persistence](#volumes-and-persistence)
- [Resetting the environment](#resetting-the-environment)
- [Troubleshooting](#troubleshooting)
- [Apple Silicon notes](#apple-silicon-notes)

## Prerequisites

| Tool | Version | Notes |
|------|---------|-------|
| Docker Desktop (macOS/Windows) or Docker Engine (Linux) | Recent; verified with Docker 29.x | Give Docker at least 4 GB of memory. The stack uses about 1 GB when idle (Keycloak ~650 MB, Kafka ~300 MB) |
| Docker Compose | v2 (`docker compose`, not `docker-compose`) | Bundled with Docker Desktop |
| GNU Make | any | Preinstalled on macOS/Linux |
| bash | 3.2+ | Used by `infra/scripts/*.sh` |
| curl | 7.75+ | Needs `--aws-sigv4` for the S3 check |

Optional host tools for manual checks: `psql`, `redis-cli`, AWS CLI v2. Every check
can also run inside the containers, so these tools are not required.

## First-time setup

```sh
cp .env.example .env      # local config; .env is git-ignored
make infra-up             # start all services, wait until healthy
make infra-check          # full verification, PASS/FAIL per check
```

`.env.example` contains working development placeholders. Change passwords and keys
in your `.env` if you want. Do it **before** the first `make infra-up`; see
[changing credentials](#changing-credentials-after-the-first-start).

## Daily use

| Command | What it does |
|---------|--------------|
| `make infra-up` | Validates config, starts containers, and **waits until every health check passes** (default timeout 180 s; override with `INFRA_WAIT_TIMEOUT=300`). Safe to re-run; it only recreates containers whose config changed |
| `make infra-down` | Stops and removes containers and the network. **Data volumes are kept** |
| `make infra-ps` | Container state, health, and published ports |
| `make infra-logs` | Follow logs for all services |
| `make infra-logs SERVICE=kafka` | Follow logs for one service (`postgres`, `redis`, `kafka`, `seaweedfs`) |
| `make infra-check` | Runs real checks against every service; exits non-zero on any failure |
| `make infra-config` | Validates `.env` and the compose file only |
| `make infra-reset` | **Destructive.** Deletes all data. See [resetting](#resetting-the-environment) |

`make up` / `make down` are aliases for `infra-up` / `infra-down`.

Plain `docker compose` also works from the repository root, because `.env` sets
`COMPOSE_FILE=infra/docker-compose.yml`:

```sh
docker compose ps
docker compose logs --tail=100 postgres
```

If you see `no configuration file provided: not found`, either your `.env` is missing
the `COMPOSE_FILE` line (copy it from `.env.example`) or you are not in the
repository root. Passing the flags explicitly always works:

```sh
docker compose --env-file .env -f infra/docker-compose.yml <command>
```

## Running vs. healthy

- **Running** means the container's main process has started. A database can be
  "running" while it is still initialising and refusing connections.
- **Healthy** means the container's health check passes. Each service's check is a
  real readiness probe:

  | Service | Health check |
  |---------|--------------|
  | postgres | `pg_isready` for the configured user and database |
  | redis | authenticated `PING` returns `PONG` |
  | kafka | broker answers a Kafka API request (`kafka-broker-api-versions.sh`) |
  | seaweedfs | master, filer, and S3 gateway HTTP endpoints all answer |
  | keycloak | `/health/ready` on the management port (9000) reports `UP` |

- `make infra-up` uses `docker compose up --wait`, which returns only when every
  service is healthy, or fails after the timeout.
- `make infra-check` goes further. It runs `SELECT 1` with your credentials, checks
  that a client without the Redis password is rejected, confirms the Kafka KRaft
  quorum has a leader, and does a full S3 object round trip. It also confirms that
  anonymous S3 access is denied.

**What this does not guarantee:**

- A healthy service can become unhealthy later. Health is a point-in-time signal.
- The four services are independent of each other, so the compose file declares
  **no `depends_on` ordering** among them. Inventing an order would imply guarantees
  that do not exist. When application services are added later, they will use
  `depends_on: condition: service_healthy`. That only governs **startup**, so
  applications must still retry connections and handle outages at runtime.
- "Healthy" says nothing about application schemas, topics, or buckets. None are
  created in M1-B.

## Ports and connection details

All ports are published on `127.0.0.1` only, so the stack is not reachable from other
machines. Host ports can be changed in `.env`. The defaults deliberately avoid the
standard ports (5432, 6379, 9092), which are often already in use.

| Service | From the host (your apps, IDE, CLI) | From other containers (`teambrain` network) | `.env` variable |
|---------|-------------------------------------|---------------------------------------------|-----------------|
| PostgreSQL | `localhost:15432` | `postgres:5432` | `POSTGRES_HOST_PORT` |
| Redis | `localhost:16379` | `redis:6379` | `REDIS_HOST_PORT` |
| Kafka | bootstrap `localhost:19092` | bootstrap `kafka:9092` | `KAFKA_HOST_PORT` |
| SeaweedFS S3 | `http://localhost:18333` | `http://seaweedfs:8333` | `SEAWEEDFS_S3_HOST_PORT` |
| Keycloak | `http://localhost:18080` | `http://keycloak:8080` | `KEYCLOAK_HOST_PORT` |

Connection strings with the `.env.example` defaults:

```text
PostgreSQL  postgresql://teambrain:change-me-postgres@localhost:15432/teambrain
            jdbc:postgresql://localhost:15432/teambrain
Redis       redis://:change-me-redis@localhost:16379
Kafka       bootstrap.servers=localhost:19092
S3          endpoint=http://localhost:18333  region=us-east-1  path-style access
            access key=teambrain-dev  secret key=change-me-seaweedfs
```

### Kafka listeners explained

Kafka tells clients which address to use for every later request (the **advertised
listener**). One broker therefore needs a separate listener per network location:

| Listener | Bound in container | Advertised as | Used by |
|----------|--------------------|---------------|---------|
| `INTERNAL` | `:9092` | `kafka:9092` | Other containers, and Kafka itself |
| `EXTERNAL` | `:9094`, published as `127.0.0.1:19092` | `localhost:19092` | Apps and tools on the host |
| `CONTROLLER` | `:9093` | — (not published) | KRaft controller traffic |

If a host client fails with an error about connecting to `kafka:9092`, it was given
the internal address. Use `localhost:19092` from the host.

Other Kafka settings to know about:

- **KRaft mode, no ZooKeeper.** One process is both broker and controller.
- **Topic auto-creation is disabled**, so a mistyped topic name fails instead of
  silently creating a new topic. Create topics explicitly.
- All replication factors are 1, because there is a single node.

### SeaweedFS endpoints

SeaweedFS runs in `mini` mode: master, volume server, filer, and S3 gateway in one
process. **Only the S3 API is published to the host**, and it requires the access
key and secret. The internal endpoints are reachable only inside the Docker network:

| Endpoint | Address (inside network) | Notes |
|----------|--------------------------|-------|
| Master | `http://seaweedfs:9333` | Cluster/volume management |
| Volume server | `http://seaweedfs:9340` | Stores file chunks |
| Filer | `http://seaweedfs:8888` | **Unauthenticated** file API, so deliberately not published |
| S3 gateway | `http://seaweedfs:8333` | Authenticated; published as `localhost:18333` |

Disabled extras: admin UI, WebDAV, Iceberg catalog, and telemetry.

## Verifying each service manually

`make infra-check` covers all of the following. These commands are for exploring
or debugging.

**PostgreSQL**

```sh
docker exec teambrain-postgres psql -U teambrain -d teambrain -c "SELECT version()"
# pgvector is available but not enabled. Enabling it is the job of a future migration:
docker exec teambrain-postgres psql -U teambrain -d teambrain \
  -c "SELECT name, default_version FROM pg_available_extensions WHERE name = 'vector'"
# From the host, if psql is installed:
psql "postgresql://teambrain:change-me-postgres@localhost:15432/teambrain"
```

**Redis**

```sh
docker exec teambrain-redis redis-cli ping            # -> PONG (password from REDISCLI_AUTH)
# From the host, if redis-cli is installed:
redis-cli -p 16379 -a change-me-redis ping
```

**Kafka** (smoke test: create a topic, produce, consume, delete)

```sh
docker exec teambrain-kafka /opt/kafka/bin/kafka-topics.sh \
  --bootstrap-server kafka:9092 --create --topic smoke-test --partitions 1 --replication-factor 1
echo "hello kafka" | docker exec -i teambrain-kafka /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server kafka:9092 --topic smoke-test
docker exec teambrain-kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server kafka:9092 --topic smoke-test --from-beginning --max-messages 1 --timeout-ms 15000
docker exec teambrain-kafka /opt/kafka/bin/kafka-topics.sh \
  --bootstrap-server kafka:9092 --delete --topic smoke-test
# Controller quorum status:
docker exec teambrain-kafka /opt/kafka/bin/kafka-metadata-quorum.sh \
  --bootstrap-server kafka:9092 describe --status
```

**SeaweedFS / S3**

With the AWS CLI:

```sh
export AWS_ACCESS_KEY_ID=teambrain-dev AWS_SECRET_ACCESS_KEY=change-me-seaweedfs AWS_REGION=us-east-1
aws --endpoint-url http://localhost:18333 s3 mb s3://demo
echo hello > /tmp/hello.txt
aws --endpoint-url http://localhost:18333 s3 cp /tmp/hello.txt s3://demo/hello.txt
aws --endpoint-url http://localhost:18333 s3 ls s3://demo
aws --endpoint-url http://localhost:18333 s3 rb s3://demo --force
```

With plain curl (7.75+), no AWS CLI needed:

```sh
S3_USER=teambrain-dev:change-me-seaweedfs
curl --aws-sigv4 "aws:amz:us-east-1:s3" --user "$S3_USER" -X PUT http://localhost:18333/demo
curl --aws-sigv4 "aws:amz:us-east-1:s3" --user "$S3_USER" -X PUT --data-binary "hello" http://localhost:18333/demo/hello.txt
curl --aws-sigv4 "aws:amz:us-east-1:s3" --user "$S3_USER" http://localhost:18333/demo/hello.txt
curl -s -o /dev/null -w '%{http_code}\n' http://localhost:18333/   # anonymous -> 403
```

Internal endpoints, from inside the container:

```sh
docker exec teambrain-seaweedfs wget -qO- http://seaweedfs:9333/cluster/status
```

## Volumes and persistence

| Named volume | Holds |
|--------------|-------|
| `teambrain-postgres-data` | All PostgreSQL databases |
| `teambrain-redis-data` | Redis append-only file |
| `teambrain-kafka-data` | Kafka topics, messages, and KRaft metadata |
| `teambrain-seaweedfs-data` | Buckets and objects, plus SeaweedFS metadata |
| `teambrain-keycloak-data` | Keycloak's embedded dev database (realm, users, groups) |

- `make infra-down`, Docker Desktop restarts, and laptop reboots **keep** all data.
- Containers have `restart: unless-stopped`. After a Docker restart they come back
  unless you stopped them with `make infra-down`.
- Only `make infra-reset` (or a manual `docker volume rm`) deletes data.
- Redis is capped at 256 MB with `noeviction`. When the cap is reached, writes fail
  instead of silently dropping keys. Settings are in `infra/redis/redis.conf`.

## Resetting the environment

```sh
make infra-reset
```

This **permanently deletes** the four volumes above, stopping and removing the
containers first. It prints a warning and asks you to type `delete`. Anything else
aborts without deleting anything. If there is no terminal (for example in a script),
it aborts unless you confirm explicitly:

```sh
TEAMBRAIN_RESET_CONFIRM=delete make infra-reset
```

Then start fresh with `make infra-up`.

## Troubleshooting

**`Missing .env`** → run `cp .env.example .env`.

**`required variable X is missing a value`** → set `X` in `.env`. Run
`make infra-config` to see every problem.

**`port is already allocated` / `address already in use`** → another program uses
that host port. Change the matching `*_HOST_PORT` in `.env`, then run
`make infra-up`. To find the program on macOS: `lsof -nP -iTCP:<port> -sTCP:LISTEN`.

**`make infra-up` times out waiting for health** → run `make infra-ps` to see which
service is not healthy, then `make infra-logs SERVICE=<name>`. A slow first start
(image download, Kafka JVM) may need `make infra-up INFRA_WAIT_TIMEOUT=300`.

<a id="changing-credentials-after-the-first-start"></a>
**Changed credentials in `.env` but nothing changed**

- *PostgreSQL:* `POSTGRES_USER`, `POSTGRES_PASSWORD`, and `POSTGRES_DB` are only
  applied when the data volume is **empty** (first start). Either change the password
  in the database (`ALTER USER teambrain PASSWORD '...'`) or reset.
- *Redis* and *SeaweedFS S3:* these are read at container start. Run `make infra-up`,
  which recreates containers whose configuration changed.

**Kafka fails to start after changing `KAFKA_CLUSTER_ID`** → the data volume was
formatted with the old id. Restore the old value or run `make infra-reset`.

**Host Kafka client tries to connect to `kafka:9092`** → use bootstrap
`localhost:19092` from the host. See [Kafka listeners](#kafka-listeners-explained).

**S3 `SignatureDoesNotMatch` / `AccessDenied`** → check the access key and secret
against `.env`. Use region `us-east-1` and path-style addressing
(`http://localhost:18333/<bucket>/<key>`).

**`make infra-check` says curl lacks `--aws-sigv4`** → upgrade curl to 7.75 or later.
The other checks still run.

**Everything is broken and you do not need the data** → `make infra-reset`, then
`make infra-up`.

**Keycloak**: admin console at http://localhost:18080 with `KC_BOOTSTRAP_ADMIN_*` from
`.env`. Those credentials only apply on Keycloak's first start; changing them later needs
`make infra-reset` or a change in the console. See [infra/keycloak/README.md](../../infra/keycloak/README.md).

## Apple Silicon notes

- All five images are published for both `linux/arm64` and `linux/amd64`. Docker
  pulls the native arm64 variant automatically, with no Rosetta emulation.
- The compose file deliberately sets **no `platform:`**. Forcing `linux/amd64` on a
  Mac would run under emulation, which is much slower, especially for Kafka.
- This setup was verified on Apple Silicon (arm64, Docker 29). It has not been run
  on an x86_64 machine yet; the same image tags are multi-arch.
