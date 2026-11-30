# Runbooks

Operational procedures for TeamBrain.

| Runbook | Covers |
|---------|--------|
| [Local infrastructure](local-infrastructure.md) | Starting, stopping, verifying, and resetting the Docker Compose stack; connection details; troubleshooting |
| [Connectors](connectors.md) | Status, schedules, credentials, webhooks, quarantine, identities |
| [Search and answers troubleshooting](search-and-answers.md) | Indexing stuck/failed, keyword-only mode, empty results, answer errors, sign-in, rate limits |
| [Permissions troubleshooting](permissions.md) | User sees nothing / too much, stale cache, revocations, Redis, source check timeouts |
| [Seeding and ingestion](seed-and-ingest.md) | `make seed`, `make ingest`, inspecting Postgres/Kafka/S3/Keycloak, troubleshooting |
| [Agents and actions](agents.md) | Runs stuck or failing, limits, stopping a run, actions awaiting approval or expired, audit trail, graph reprocessing |

Deployment and production operations (staging, single host) are in [docs/operations](../operations):
[deployment](../operations/deployment.md), [monitoring](../operations/monitoring.md),
[backup and recovery](../operations/backup-and-recovery.md), [runbook](../operations/runbook.md).
