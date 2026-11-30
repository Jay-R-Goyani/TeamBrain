#!/bin/sh
# Restores a backup made by backup.sh into the stack: stops the app, replaces both databases and
# the document store, starts the app (Flyway then migrates if the backup is older). Destructive.
#   ./infra/deploy/scripts/restore.sh backups/<timestamp> --yes
set -eu
. "$(dirname "$0")/common.sh"
IN="${1:?usage: restore.sh <backup dir> --yes}"
[ "${2:-}" = "--yes" ] || { echo "This replaces all data in the stack; add --yes to confirm." >&2; exit 1; }
( cd "$IN" && shasum -a 256 -c SHA256SUMS )
USER="$(env_value POSTGRES_USER || true)"; USER="${USER:-teambrain}"
DB="$(env_value POSTGRES_DB || true)"; DB="${DB:-teambrain}"
echo "== stopping the app and Keycloak"
$COMPOSE stop caddy web core keycloak
for d in "$DB" keycloak; do
  echo "== restoring $d"
  $COMPOSE exec -T postgres psql -U "$USER" -d postgres -v ON_ERROR_STOP=1 \
    -c "DROP DATABASE IF EXISTS \"$d\" WITH (FORCE)" -c "CREATE DATABASE \"$d\""
  $COMPOSE exec -T postgres pg_restore -U "$USER" -d "$d" --no-owner --exit-on-error < "$IN/$d.dump"
done
echo "== restoring the document store"
$COMPOSE stop seaweedfs
docker run --rm -v teambrain-staging-seaweedfs:/data -v "$(cd "$IN" && pwd)":/backup:ro alpine:3.22 \
  sh -c 'rm -rf /data/* && tar -xzf /backup/seaweedfs.tar.gz -C /data'
echo "== starting"
$COMPOSE up -d --wait
echo "Restored from $IN"
