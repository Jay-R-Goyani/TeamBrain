#!/bin/sh
# Consistent dumps of TeamBrain's and Keycloak's databases, plus the document store, into
# backups/<timestamp>/. Safe to run while the stack serves traffic (pg_dump takes a snapshot).
#   BACKUP_DIR=/path ./infra/deploy/scripts/backup.sh
set -eu
. "$(dirname "$0")/common.sh"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT="${BACKUP_DIR:-$ROOT/backups}/$STAMP"
mkdir -p "$OUT"
USER="$(env_value POSTGRES_USER || true)"; USER="${USER:-teambrain}"
DB="$(env_value POSTGRES_DB || true)"; DB="${DB:-teambrain}"
for d in "$DB" keycloak; do
  echo "== pg_dump $d"
  $COMPOSE exec -T postgres pg_dump -U "$USER" -d "$d" -Fc > "$OUT/$d.dump"
done
echo "== document store (SeaweedFS volume)"
docker run --rm -v teambrain-staging-seaweedfs:/data:ro -v "$OUT":/backup alpine:3.22 \
  tar -czf /backup/seaweedfs.tar.gz -C /data .
( cd "$OUT" && shasum -a 256 ./* > SHA256SUMS )
echo "Backup written to $OUT"
ls -l "$OUT"
