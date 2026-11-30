# Backup and recovery

## What holds state, and what can be rebuilt

| Data | Where | If lost |
|---|---|---|
| Tenants, users, groups, source identities, ACLs | PostgreSQL `teambrain` | users/groups re-import from the identity provider; source identities and ACLs come back with the next full sync |
| Connector configuration and **encrypted credentials** | PostgreSQL | **not reconstructable**: admins reconnect each source (OAuth again, API tokens again) |
| Documents (metadata, text), versions, tombstones | PostgreSQL | a full sync (reconcile) re-reads everything the sources still have |
| Original files | SeaweedFS (S3) | re-fetched by a full sync |
| Chunks, keyword index, embeddings | PostgreSQL | rebuilt: `make reindex TENANT=<slug>` (re-embedding costs model time) |
| Knowledge graph (entities, relationships, evidence) | PostgreSQL | rebuilt from indexed documents: Admin → Overview → Reprocess |
| Conversations, feedback | PostgreSQL | **not reconstructable** (users' own history) |
| Agent runs, proposed/decided actions | PostgreSQL | **not reconstructable** |
| Audit events | PostgreSQL | **not reconstructable** |
| AI usage | PostgreSQL | **not reconstructable** (aggregates also in metrics) |
| Keycloak realm, users, credentials, sessions | PostgreSQL `keycloak` | realm re-imports from the JSON file; users from your source; **passwords and sessions are lost** |
| Kafka topics | Kafka volume | nothing needs them back: the outbox (`event_publication`) re-sends what wasn't delivered |
| Redis | memory only | a cache; rebuilt on demand |
| Connector credential key (`TEAMBRAIN_SECRETS_KEY`) | your secret manager | **without it no stored credential decrypts**: keep it with (but apart from) the backups |

So the backup must contain both PostgreSQL databases; SeaweedFS is worth including (it saves a full
re-fetch) but not essential.

## Backup

```sh
./infra/deploy/scripts/backup.sh                  # → backups/<UTC timestamp>/
BACKUP_DIR=/mnt/backups ./infra/deploy/scripts/backup.sh
```

It writes `teambrain.dump` and `keycloak.dump` (`pg_dump -Fc`, consistent snapshots taken while the
stack serves traffic), `seaweedfs.tar.gz`, and `SHA256SUMS`. Schedule it (cron or a systemd timer)
at least daily, copy the directory off the host, keep 7 daily and 4 weekly copies, and encrypt it at
rest: the dumps contain document text and user names.

With a managed PostgreSQL, use its point-in-time recovery instead of the dump and keep the script
for the document store.

## Restore

```sh
./infra/deploy/scripts/restore.sh backups/<timestamp> --yes
```

The script checks the checksums, stops Caddy, web, core and Keycloak, recreates both databases from
the dumps, replaces the document store, and starts everything again (Flyway migrates if the backup
came from an older version). Then run `./infra/deploy/scripts/smoke.sh`.

**Rehearsed on 2026-11-30** against the staging stack with the demo company: a backup in 6.5 s
(9 MB database dump), then all conversations and graph relationships deleted, then a restore in
33 s. Row counts matched the backup exactly (2,057 documents, 2,082 chunks, 8 conversations, 637
graph relationships, 2 actions, 49 audit events); the smoke checks (12/12) and the browser journeys
(sign-in through the restored Keycloak, chat, sources, permissions: 6 passed, 1 skipped) passed
afterwards.

## Partial recovery

| Situation | Do |
|---|---|
| Search results stale or missing for one source | Admin → Connections → Sync now (incremental), or wait for the daily reconcile |
| Search index damaged, embedding model changed | `make reindex TENANT=<slug>` (or `POST /api/v1/admin/indexing/reindex?tenant=`) |
| Indexing failures after a fix | `POST /api/v1/admin/indexing/retry?tenant=` |
| Graph wrong after an extractor change | Admin → Overview → Reprocess (rebuilds from the documents) |
| A connector's credentials broken | reconnect it (Admin → Connections); its documents stay and update on the next sync |
| A tenant's data must be reset (demo) | `./infra/deploy/scripts/seed-demo.sh` (idempotent; re-imports users and re-syncs) |
| A deleted connector added back | its documents return on the first sync (tombstones from the removal are revived) |

## Disaster recovery

1. Provision a host, install Docker, check out the release tag.
2. Restore `infra/deploy/.env` and the secrets (including `TEAMBRAIN_SECRETS_KEY`) from the secret manager.
3. `docker compose -f infra/deploy/docker-compose.yml --env-file infra/deploy/.env up -d --wait`.
4. `./infra/deploy/scripts/restore.sh <latest backup> --yes`, then `smoke.sh`.
5. Point DNS at the new host. Connector syncs resume on schedule and catch up incrementally.

Recovery point: the age of the last backup. Recovery time measured in the rehearsal: under a
minute for the demo-sized dataset, plus image pulls.
