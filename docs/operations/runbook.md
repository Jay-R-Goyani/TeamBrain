# Operations runbook: troubleshooting and incident response

Commands assume the deploy stack: `C="docker compose -f infra/deploy/docker-compose.yml --env-file infra/deploy/.env"`.
Local development has its own runbooks in [docs/runbooks](../runbooks/README.md).

## First checks

```sh
$C ps                                    # every service healthy?
./infra/deploy/scripts/smoke.sh          # public URLs, TLS, headers, health, metrics
$C logs --since 15m core | grep -E '"level":"(WARN|ERROR)"'
```

A user's error message quotes an `errorId`: it is the request id, so
`$C logs core | grep <errorId>` shows every line of that request.

## Symptoms

| Symptom | Likely cause | Check | Fix |
|---|---|---|---|
| Nobody can sign in | Keycloak down, wrong `AUTH_DOMAIN`, certificate | `$C ps keycloak`, OIDC discovery in `smoke.sh` | restart Keycloak; fix DNS/TLS |
| Signed in, but "No TeamBrain access" | user missing, disabled, no `tenant` attribute, workspace suspended | Admin → Users; Keycloak user attributes | import the user / set the attribute / reactivate |
| All API calls 401 | issuer mismatch (`KEYCLOAK_ISSUER` vs token `iss`) | core log `Jwt issuer` | make `AUTH_DOMAIN`/`PUBLIC_PORT_SUFFIX` match the public URL |
| Answers: "The answer service is unavailable" | chat model down or slow | `teambrain_answers_errors_total`; model endpoint | restore the model; search keeps working |
| Answers: "busy, try again" (429) | more model calls than `TEAMBRAIN_LLM_MAX_CONCURRENCY` | `teambrain_answers_busy_total` | raise concurrency with model capacity |
| Search keyword-only | embedding model down/slow (2 s deadline, 30 s breaker) | `teambrain_embeddings_query_fallbacks_total` | restore the model; it recovers by itself |
| New documents not searchable | indexing backlog or failures | Admin → Overview (indexing), `document_index` statuses | fix the cause (model, size limits), then `/admin/indexing/retry` |
| A source stops updating | auth revoked (needs reauthorization), reconcile failing (backing off), rate limits | Admin → Connections → status, Sync history | reconnect / fix the source; a sync is retried with backoff |
| "Couldn't index N" on a connector | documents over the limits or unreadable | Sync history errors (ids and types only) | expected for oversized/corrupt files |
| Graph or people answers stale | graph backlog | Admin → Overview (graph) | wait, or Reprocess |
| Core restarting | out of memory (`ExitOnOutOfMemoryError`), DB unreachable | `$C logs core`, `docker inspect` exit code | raise `deploy.resources.limits.memory`; check PostgreSQL |
| Disk full | PostgreSQL WAL / SeaweedFS growth | `docker system df -v` | add disk; retention purges run daily |

## Background work after a crash

Nothing needs manual repair after a crash or restart:

- **Syncs** hold a per-connector database lock; a run left `running` by a dead instance is marked
  failed at the next start, and the cursor resumes from the last committed page.
- **Indexing** claims documents with a lease (`SKIP LOCKED`, 5 minutes); expired leases are taken
  again; failures retry with backoff up to 5 times, then show as failed.
- **Graph extraction** runs on one instance at a time (advisory lock); pending documents are found
  again from the database.
- **Events** to Kafka are stored first (outbox) and re-sent every 5 minutes and at start.
- **Agent runs** left running are failed at start; **actions** left approved/executing are marked
  failed with "interrupted" (simulated execution never sent anything).

## Incident response

1. **Triage.** Is it security (leak, unauthorized access, exposed secret) or availability? Security
   incidents go to the security owner immediately.
2. **Contain.**
   - A workspace misbehaving or compromised: suspend it (`PUT /api/v1/admin/tenants/{slug}/status`
     with `{"status":"suspended"}`, platform admin). Its users are locked out of the whole API at
     once and its connectors stop syncing.
   - A user account compromised: disable it (Admin → Users, or Keycloak); its live tokens stop working.
   - A connector credential exposed: remove the connector (documents are tombstoned), revoke the
     token at the provider, reconnect with a new one.
   - The credential key exposed: rotate it (deployment guide), then revoke and reconnect every
     connector's credentials.
   - A document with content that must not be shown: change its permissions at the source and
     trigger Sync now; the late check also hides it within 10 minutes of the source change.
3. **Investigate.** Admin → Activity (audit trail of agent runs, actions, security events),
   `audit_event` for the platform view, request ids in logs. Logs and audit never contain content.
4. **Recover.** Restore from backup only for data loss or corruption ([backup and recovery](backup-and-recovery.md)).
5. **Review.** Write down timeline, cause, fix and the test that will catch it next time.

## Rollback

Start the previous image tag (`TEAMBRAIN_VERSION=<previous> $C up -d --wait core web`). Migrations
are additive and older versions ignore newer ones. Restore the pre-release backup only if the
release changed data in a way the old version can't read.
