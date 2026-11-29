# Runbook: Seeding and ingestion

Getting Kayzen Technology and the GitLab handbook into a local TeamBrain, and checking each piece.
Run from the repository root with the stack up (`make infra-up`).

## 1. Seed identities

```sh
make seed
```

1. Generates `kayzen/generated/kayzen-technology` (deterministic; regenerating gives identical files).
2. Runs the core app once with `--teambrain.task=seed`: Flyway migrates the database, then the
   Kayzen tenant, 200 users, 14 groups and their memberships are upserted.
3. Pushes users and nested groups to Keycloak realm `teambrain` (partial import, overwrite).
4. `kayzen-verify`: compares generated data, Postgres and Keycloak (users, ids, groups, nesting,
   every user's memberships). Fails loudly on any mismatch.

Safe to repeat: the second run reports `0 added, 0 removed` memberships and the same counts.

## 2. Ingest documents

```sh
make handbook-clone     # once; optional
make ingest
```

Registers (if missing) the `kayzen` and `gitlab-handbook` connectors for tenant `kayzen` and runs one
sync of each. Expected first run: Kayzen `created=1995` (+5 source deletions kept as tombstones),
handbook `created≈4200` depending on the clone. A second `make ingest` reports `pages=1` and
all counters 0 for both.

With `make app-run` running, the scheduler re-syncs every 5 minutes, and you can trigger a sync:

```sh
curl -s 'localhost:8080/api/v1/admin/connectors?tenant=kayzen'
curl -s -X POST localhost:8080/api/v1/admin/connectors/<id>/sync
```

To pick up handbook changes: `make handbook-update && make ingest`.

## 3. Inspect

**PostgreSQL**

```sh
docker compose exec postgres psql -U teambrain -d teambrain
```
```sql
SELECT count(*) FROM app_user;                                     -- 200
SELECT group_key, (SELECT group_key FROM user_group p WHERE p.id = g.parent_group_id) parent FROM user_group g;
SELECT source, count(*) FILTER (WHERE deleted_at IS NULL) FROM document GROUP BY 1;
SELECT external_id, title, acl FROM document WHERE title = 'Salary Bands FY2026';   -- ["g:kayzen:hr"]
SELECT c.name, s.status, s.last_run_stats FROM sync_cursor s JOIN connector c ON c.id = s.connector_id;
SELECT count(*) FILTER (WHERE completion_date IS NULL) AS unsent FROM event_publication;   -- 0
```

**Kafka events**

```sh
docker exec teambrain-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 \
  --topic connector.changes --from-beginning --formatter-property print.key=true --max-messages 3
docker exec teambrain-kafka /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server kafka:9092 --topic connector.changes
```

**Object storage** (raw content; key is in `document.object_key`)

```sh
export AWS_ACCESS_KEY_ID=teambrain-dev AWS_SECRET_ACCESS_KEY=change-me-seaweedfs AWS_REGION=us-east-1
aws --endpoint-url http://localhost:18333 s3 ls s3://teambrain-documents/ | head
aws --endpoint-url http://localhost:18333 s3 cp "s3://teambrain-documents/<object_key>" -
```

**Keycloak**: http://localhost:18080 → admin console (credentials in `.env`) → realm
`teambrain` → Users / Groups. Or `make kayzen-verify`.

## Troubleshooting

| Symptom | Fix |
|---------|-----|
| `No .env found` | `cp .env.example .env` |
| `Need Python 3.10+` | install one, or `make seed PYTHON=/path/to/python3.12` |
| `realm 'teambrain' doesn't exist` | Keycloak imports it on first start; check `make infra-logs SERVICE=keycloak`. If its volume predates the realm file, `make infra-reset` |
| `admin login failed (HTTP 401)` | `KC_BOOTSTRAP_ADMIN_*` changed after Keycloak's first start; the original values still apply (or reset) |
| `KC_BOOTSTRAP_ADMIN_USERNAME ... not set` | Your `.env` predates M1-F; copy the Keycloak and `TEAMBRAIN_SECRETS_*` lines from `.env.example` |
| `No Kayzen dataset at ...` | `make kayzen-generate` (or `make seed`) |
| Handbook sync failed: repository not found | `make handbook-clone` |
| `a sync is already running` (409) | another instance/thread holds the connector's lock; wait, or check `sync_cursor.status` |
| Sync `failed` | `GET /api/v1/admin/connectors/<id>` → `sync.lastError`; fix and sync again, it resumes from the saved cursor |
| Flyway checksum error at startup | a migration that was already applied was edited; restore it and add a new migration instead |
| Events stay unsent (`completion_date IS NULL`) | Kafka was down; they're re-sent on the next app start |
