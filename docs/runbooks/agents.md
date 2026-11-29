# Runbook: Agents, approved actions and the graph

```sh
A="Authorization: Bearer $(make -s user-token USER_EMAIL=aadi.naik@kayzen.tech)"; API=localhost:8080/api/v1
curl -s -H "$A" "$API/agent/tools" | jq                                   # the tool catalogue and limits
curl -s -H "$A" -X POST "$API/agent/tasks" -H 'Content-Type: application/json' \
  -d '{"request":"Who can help me debug Kafka consumer lag?"}' | jq '.taskId, .activities, .actions'
curl -s -H "$A" "$API/agent/tasks/<taskId>" | jq '.steps'                 # tool, status, summary, duration per step
curl -s -H "$A" "$API/agent/actions" | jq                                 # proposals awaiting this user's decision
W="Authorization: Bearer $(make -s user-token USER_EMAIL=aarush.nath@kayzen.tech)"   # a workspace admin
curl -s -H "$W" "$API/workspace/agents" | jq                              # runs by status, running, actions, limits
curl -s -H "$W" "$API/workspace/audit?category=action&limit=50" | jq      # the audit trail
```

| Symptom | Check | Fix |
|---------|-------|-----|
| A run shows "Stopped looking further (limit reached)" | `teambrain.agents.max-tool-calls` (8), `task-timeout` (60 s) | raise the limit, or ask a narrower question; the answer still uses what was found |
| A step is "(skipped)" | `GET /agent/tasks/{id}` → `steps[].error`: `timed out after …` or an exception | `tool-timeout` (15 s) or the service behind the tool (search, graph); the run continues without it |
| 429 "you already have an agent run in progress" | `max-concurrent-tasks` (2 per user) | stop the other run (`POST /agent/tasks/{id}/cancel`) or wait |
| 429 "too many requests" | `requests-per-minute` (20) | wait a minute |
| Tasks stuck in `running` after a restart | they are marked `failed` ("interrupted by a restart") at startup | none needed; the chat shows the error |
| Answer has no people although experts exist | the question isn't recognized as a people question (see `AnswerService.asksForPeople`) | phrase it "who knows / worked on / can help with …" |
| A proposal can't be approved: 409 "payload changed" | the card is stale (edited elsewhere) | reload; approve the hash shown now |
| 409 "already decided or has expired" | `status` is not `awaiting_approval`, or `expires_at` passed (`action-expiry`, 24 h) | ask again to get a new proposal |
| Approving returns `failed` | `error` on the action; log "Action … failed" | the executor threw or exceeded `execution-timeout` (20 s); approve a new proposal |
| App refuses to start: "action-mode must be 'simulated'" | `TEAMBRAIN_ACTION_MODE` | only `simulated` is implemented |
| Incidents or new project pages missing from the graph | `GET /workspace/graph` → pending/failed; extractor version `rules-v2` | wait for the worker (5 s polls) or **Reprocess** in Admin → Overview |
| Audit trail empty for agents | `audit_event` rows with `action LIKE 'agent.%'` | runs only audit when they start; check the app log for "Agent task … failed" |

Audit events never contain document, ticket or message text: ids, statuses, counts, durations,
and the payload hash on approval.
