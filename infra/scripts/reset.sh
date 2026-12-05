#!/usr/bin/env bash
# Stops the stack and deletes its volumes. Asks you to type "delete" first;
# for scripts, set TEAMBRAIN_RESET_CONFIRM=delete instead.

set -eu

root="$(cd "$(dirname "$0")/../.." && pwd)"

if [ ! -f "$root/.env" ]; then
  echo "No .env found. Run: cp .env.example .env" >&2
  exit 1
fi

cat <<'EOF'
This permanently deletes all local TeamBrain data:

  teambrain-postgres-data
  teambrain-redis-data
  teambrain-kafka-data
  teambrain-seaweedfs-data
  teambrain-keycloak-data
  teambrain-prometheus-data, teambrain-tempo-data, teambrain-grafana-data (if observability was started)

Generated files (kayzen/generated) and the handbook clone (.data) are not touched.

EOF

answer="${TEAMBRAIN_RESET_CONFIRM:-}"
if [ -z "$answer" ]; then
  if [ ! -t 0 ]; then
    echo "No terminal to confirm on and TEAMBRAIN_RESET_CONFIRM isn't set. Nothing deleted." >&2
    exit 1
  fi
  printf 'Type "delete" to continue: '
  read -r answer || true
fi

if [ "$answer" != "delete" ]; then
  echo "Aborted, nothing deleted."
  exit 1
fi

docker compose --env-file "$root/.env" -f "$root/infra/docker-compose.yml" --profile observability down --volumes --remove-orphans
echo "Done. Run 'make infra-up' to start fresh."
