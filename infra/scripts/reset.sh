#!/usr/bin/env bash
# DESTRUCTIVE: stop the TeamBrain local infrastructure and DELETE its data volumes.
#
# Usage: infra/scripts/reset.sh      (or: make infra-reset)
#
# Asks you to type "delete" to confirm. For non-interactive use (e.g. scripts),
# set TEAMBRAIN_RESET_CONFIRM=delete instead. Without either, nothing is deleted.

set -eu

ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
ENV_FILE="$ROOT_DIR/.env"
COMPOSE_FILE="$ROOT_DIR/infra/docker-compose.yml"

if [ ! -f "$ENV_FILE" ]; then
  echo "infra-reset: .env missing. Run: cp .env.example .env" >&2
  exit 1
fi

cat <<'EOF'
============================================================================
  WARNING: this PERMANENTLY DELETES all local TeamBrain infrastructure data:

    teambrain-postgres-data    (all PostgreSQL databases)
    teambrain-redis-data       (all Redis data)
    teambrain-kafka-data       (all Kafka topics and messages)
    teambrain-seaweedfs-data   (all stored objects and buckets)

  Containers are stopped and removed. Nothing outside these volumes is touched.
  This cannot be undone.
============================================================================
EOF

confirm="${TEAMBRAIN_RESET_CONFIRM:-}"
if [ -z "$confirm" ]; then
  if [ -t 0 ]; then
    printf 'Type "delete" to continue, anything else to abort: '
    read -r confirm || confirm=""
  else
    echo "infra-reset: no terminal for confirmation and TEAMBRAIN_RESET_CONFIRM not set. Aborted; nothing deleted." >&2
    exit 1
  fi
fi

if [ "$confirm" != "delete" ]; then
  echo "Aborted. Nothing was deleted."
  exit 1
fi

docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" down --volumes --remove-orphans
echo "Local infrastructure data deleted. Start fresh with: make infra-up"
