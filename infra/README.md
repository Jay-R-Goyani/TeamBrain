# infra

Infrastructure definitions.

| Path | Purpose | Status |
|------|---------|--------|
| `docker-compose.yml` | Local PostgreSQL (pgvector), Redis, Kafka (KRaft), SeaweedFS, Keycloak | Implemented (M1-B, Keycloak M1-F) |
| `keycloak/` | Realm import file + docs ([README](keycloak/README.md)) | Implemented (M1-F) |
| `redis/redis.conf` | Redis settings (persistence, memory cap) | Implemented (M1-B) |
| `scripts/check.sh` | Verification: PASS/FAIL per check, non-zero exit on failure | Implemented (M1-B) |
| `scripts/reset.sh` | Destructive data reset with typed confirmation | Implemented (M1-B) |
| `terraform/` | AWS resources for demos only | Planned |

Ollama is not part of the stack yet.

## Quick start

```sh
cp .env.example .env
make infra-up
make infra-check
```

| Service | Image | Host address |
|---------|-------|--------------|
| PostgreSQL 17 + pgvector | `pgvector/pgvector:0.8.7-pg17-bookworm` | `localhost:15432` |
| Redis | `redis:8.8.4-alpine` | `localhost:16379` |
| Kafka (KRaft) | `apache/kafka:4.3.2` | `localhost:19092` |
| SeaweedFS (S3 API) | `chrislusf/seaweedfs:4.54` | `http://localhost:18333` |
| Keycloak | `quay.io/keycloak/keycloak:26.8.2` | `http://localhost:18080` |

This is a **development-only** setup, not production configuration. Everything
else is in the runbook:
[docs/runbooks/local-infrastructure.md](../docs/runbooks/local-infrastructure.md)
(commands, connection details, persistence, reset, troubleshooting, Apple Silicon).
