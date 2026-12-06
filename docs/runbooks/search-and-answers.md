# Runbook: Search and answers troubleshooting

```sh
A="Authorization: Bearer $(make -s admin-token)"; API=localhost:8080/api/v1/admin
curl -s -H "$A" "$API/indexing/status?tenant=kayzen" | jq        # states, chunks, embedded, lag, failures
curl -s -X POST -H "$A" "$API/indexing/retry?tenant=kayzen"       # re-queue failed documents
curl -s -X POST -H "$A" "$API/indexing/reindex?tenant=kayzen"     # re-index everything
```

| Symptom | Check | Fix |
|---------|-------|-----|
| A new document isn't searchable | `document_index` row: `SELECT status, attempts, last_error FROM document_index WHERE document_id = '…'` | `pending`: wait (worker polls every 5 s); `failed`: fix the cause, then `/indexing/retry`; no row: restart the app (catch-up) or `/indexing/reindex` |
| `last_error` "extraction timed out" / "could not parse" | content type, size | corrupt or exotic file; it stays findable by title |
| Search says `mode: keyword` | log "Embeddings disabled", `/indexing/status` → `embeddingModel` | start Ollama / fix `TEAMBRAIN_EMBEDDINGS_*`; dimensions must be 768 |
| `embeddedChunks` < `chunks` and not growing | log "Embedding … failed" | provider down or rate-limited; it retries every poll |
| Searches return nothing, even for admins' test users | `GET /admin/permissions/users/<id>/documents/<doc>` → `STALE_UNVERIFIABLE` | connectors haven't confirmed permissions for > 10 min: the scheduler must run (`TEAMBRAIN_SCHEDULER_ENABLED=true`, connectors enabled and syncing) |
| A user sees a document they shouldn't | permissions runbook | |
| Answer says "couldn't find enough information" | search the same question: are the right passages in the top results? | rephrase; check the user can read the document; check indexing |
| Answer status `ERROR` | log "Answer generation failed" | model server down or slow (timeout 120 s); search still works |
| 429 errors | per-user limits: search 120/min, answers 20/min | `teambrain.search.requests-per-minute`, `teambrain.answers.requests-per-minute` |
| Web app shows "No TeamBrain access" | `/api/v1/me` 403 | the Keycloak user has no `tenant` attribute or no matching `app_user` (`make seed`) |
| Web sign-in fails | Keycloak client `teambrain-web` redirect URIs include `http://localhost:5173/*` | `make seed` re-applies the client mapper |
| Search slow | `teambrain.search` timer; `EXPLAIN ANALYZE` the keyword query | see [measured search latency](../results.md#search-latency-and-throughput) |
