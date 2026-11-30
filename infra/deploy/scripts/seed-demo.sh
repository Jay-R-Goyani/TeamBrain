#!/bin/sh
# Loads the synthetic Kayzen demo company into a running stack: users and groups (TeamBrain and
# Keycloak), then one sync of its documents. Idempotent: run it again to reset the demo content to
# the generated dataset. Demo passwords only when TEAMBRAIN_DEMO_PASSWORD is set in the env file.
set -eu
. "$(dirname "$0")/common.sh"
DATA="${KAYZEN_DATA:-$ROOT/kayzen/generated/kayzen-technology}"
[ -f "$DATA/tenant.json" ] || { echo "No dataset at $DATA (make kayzen-generate)" >&2; exit 1; }
task() {
  $COMPOSE run --rm -T -e TEAMBRAIN_TASK="$1" -e SPRING_MAIN_WEB_APPLICATION_TYPE=none \
    -e TEAMBRAIN_SCHEDULER_ENABLED=false -e TEAMBRAIN_INDEXING_WORKER=false core
}
echo "== users and groups (TeamBrain)"
task seed
echo "== users and groups (Keycloak, admin port 127.0.0.1:$(env_value KEYCLOAK_ADMIN_PORT || echo 28080))"
PY="$ROOT/kayzen/.venv/bin/python"
[ -x "$PY" ] || { echo "No generator venv (make kayzen-venv)" >&2; exit 1; }
(cd "$ROOT/kayzen" && "$PY" -m kayzen_gen keycloak-sync --data "$DATA" \
  --url "http://localhost:$(env_value KEYCLOAK_ADMIN_PORT || echo 28080)" --env-file "$ENV_FILE")
echo "== documents (one sync; indexing and the graph continue in the background)"
task ingest
echo "Done. Sign in at https://$(env_value TEAMBRAIN_DOMAIN)$(env_value PUBLIC_PORT_SUFFIX)"
