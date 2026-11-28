#!/usr/bin/env bash
# Verify the TeamBrain local infrastructure (M1-B).
#
# Goes beyond "the container is running": each service is asked to do real work
# (run a query, answer PING, serve a Kafka API request, store and read an object).
#
# Usage: infra/scripts/check.sh      (or: make infra-check)
# Exit code: 0 if every check passes, 1 otherwise.
#
# Compatible with macOS's default bash 3.2.

set -u

ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
ENV_FILE="$ROOT_DIR/.env"
COMPOSE_FILE="$ROOT_DIR/infra/docker-compose.yml"

FAILURES=0
pass() { printf '  [PASS] %-10s %s\n' "$1" "$2"; }
fail() { printf '  [FAIL] %-10s %s\n' "$1" "$2"; FAILURES=$((FAILURES + 1)); }
section() { printf '\n%s\n' "$1"; }

# Read KEY from .env without executing the file. Strips surrounding quotes.
env_get() {
  local value
  value="$(grep -E "^$1=" "$ENV_FILE" 2>/dev/null | tail -n 1 | cut -d= -f2-)"
  value="${value%\"}"; value="${value#\"}"
  value="${value%\'}"; value="${value#\'}"
  printf '%s' "$value"
}

compose() { docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" "$@"; }

# TCP reachability from the host (uses bash's /dev/tcp; no extra tools needed).
port_open() { (exec 3<>"/dev/tcp/127.0.0.1/$1") >/dev/null 2>&1; }

echo "TeamBrain infrastructure check"

# --- Tooling -----------------------------------------------------------------
section "Tooling"
if ! command -v docker >/dev/null 2>&1; then
  fail docker "docker CLI not found on PATH (install Docker Desktop or Docker Engine)"
  echo; echo "RESULT: FAIL (cannot continue without Docker)"; exit 1
fi
pass docker "docker CLI found ($(docker version --format '{{.Client.Version}}' 2>/dev/null))"

if ! docker info >/dev/null 2>&1; then
  fail docker "Docker daemon not reachable (is Docker Desktop running?)"
  echo; echo "RESULT: FAIL (cannot continue without the Docker daemon)"; exit 1
fi
pass docker "Docker daemon reachable ($(docker version --format '{{.Server.Arch}}' 2>/dev/null))"

if ! docker compose version >/dev/null 2>&1; then
  fail compose "'docker compose' (v2) not available"
  echo; echo "RESULT: FAIL (cannot continue without Docker Compose v2)"; exit 1
fi
pass compose "Docker Compose found ($(docker compose version --short 2>/dev/null))"

if [ ! -f "$ENV_FILE" ]; then
  fail config ".env missing. Run: cp .env.example .env"
  echo; echo "RESULT: FAIL (cannot continue without .env)"; exit 1
fi
if compose config --quiet 2>/dev/null; then
  pass config ".env present and compose configuration valid"
else
  fail config "compose configuration invalid: run 'make infra-config' for details"
  echo; echo "RESULT: FAIL"; exit 1
fi

POSTGRES_DB="$(env_get POSTGRES_DB)"
POSTGRES_USER="$(env_get POSTGRES_USER)"
POSTGRES_HOST_PORT="$(env_get POSTGRES_HOST_PORT)"; POSTGRES_HOST_PORT="${POSTGRES_HOST_PORT:-15432}"
REDIS_HOST_PORT="$(env_get REDIS_HOST_PORT)"; REDIS_HOST_PORT="${REDIS_HOST_PORT:-16379}"
KAFKA_HOST_PORT="$(env_get KAFKA_HOST_PORT)"; KAFKA_HOST_PORT="${KAFKA_HOST_PORT:-19092}"
S3_PORT="$(env_get SEAWEEDFS_S3_HOST_PORT)"; S3_PORT="${S3_PORT:-18333}"
S3_ACCESS_KEY="$(env_get SEAWEEDFS_S3_ACCESS_KEY)"
S3_SECRET_KEY="$(env_get SEAWEEDFS_S3_SECRET_KEY)"

# --- Containers ----------------------------------------------------------------
# "running" only means the process started; "healthy" means its health check
# (a real readiness probe) is passing. Both are required.
section "Containers (running + Docker health status)"
for svc in postgres redis kafka seaweedfs; do
  cid="$(compose ps --all -q "$svc" 2>/dev/null)"
  if [ -z "$cid" ]; then
    fail "$svc" "container not created (run: make infra-up)"
    continue
  fi
  state="$(docker inspect -f '{{.State.Status}}' "$cid" 2>/dev/null)"
  health="$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "$cid" 2>/dev/null)"
  if [ "$state" = "running" ] && [ "$health" = "healthy" ]; then
    pass "$svc" "running, healthy"
  else
    fail "$svc" "state=$state health=$health (see: make infra-logs SERVICE=$svc)"
  fi
done

# --- PostgreSQL ----------------------------------------------------------------
section "PostgreSQL"
if compose exec -T postgres pg_isready -U "$POSTGRES_USER" -d "$POSTGRES_DB" >/dev/null 2>&1; then
  pass postgres "pg_isready: accepting connections"
else
  fail postgres "pg_isready: not accepting connections"
fi
result="$(compose exec -T postgres psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -tAc 'SELECT 1' 2>/dev/null | tr -d '[:space:]')"
if [ "$result" = "1" ]; then
  pass postgres "authenticated query 'SELECT 1' as $POSTGRES_USER on $POSTGRES_DB"
else
  fail postgres "could not run 'SELECT 1' as $POSTGRES_USER on $POSTGRES_DB"
fi
result="$(compose exec -T postgres psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -tAc \
  "SELECT default_version FROM pg_available_extensions WHERE name = 'vector'" 2>/dev/null | tr -d '[:space:]')"
if [ -n "$result" ]; then
  pass postgres "pgvector extension available (version $result, not yet enabled)"
else
  fail postgres "could not confirm the pgvector extension is available"
fi
if port_open "$POSTGRES_HOST_PORT"; then
  pass postgres "host port 127.0.0.1:$POSTGRES_HOST_PORT reachable"
else
  fail postgres "host port 127.0.0.1:$POSTGRES_HOST_PORT not reachable"
fi

# --- Redis -----------------------------------------------------------------------
section "Redis"
result="$(compose exec -T redis redis-cli ping 2>/dev/null | tr -d '[:space:]')"
if [ "$result" = "PONG" ]; then
  pass redis "authenticated PING -> PONG"
else
  fail redis "authenticated PING failed (got: '${result:-nothing}')"
fi
# Security: a client without the password must be rejected.
result="$(compose exec -T -e REDISCLI_AUTH= redis redis-cli ping 2>/dev/null | tr -d '[:space:]')"
case "$result" in
  NOAUTH*) pass redis "unauthenticated PING rejected (NOAUTH)" ;;
  *)       fail redis "unauthenticated PING was not rejected (got: '${result:-nothing}')" ;;
esac
if port_open "$REDIS_HOST_PORT"; then
  pass redis "host port 127.0.0.1:$REDIS_HOST_PORT reachable"
else
  fail redis "host port 127.0.0.1:$REDIS_HOST_PORT not reachable"
fi

# --- Kafka -----------------------------------------------------------------------
section "Kafka"
if compose exec -T kafka /opt/kafka/bin/kafka-broker-api-versions.sh \
     --bootstrap-server kafka:9092 >/dev/null 2>&1; then
  pass kafka "broker answers API requests on internal listener kafka:9092"
else
  fail kafka "broker did not answer on internal listener kafka:9092"
fi
quorum="$(compose exec -T kafka /opt/kafka/bin/kafka-metadata-quorum.sh \
  --bootstrap-server kafka:9092 describe --status 2>/dev/null)"
leader="$(printf '%s\n' "$quorum" | awk -F: '/^LeaderId/ {gsub(/[[:space:]]/, "", $2); print $2}')"
if [ -n "$leader" ] && [ "$leader" != "-1" ]; then
  pass kafka "KRaft controller quorum has a leader (LeaderId=$leader)"
else
  fail kafka "KRaft controller quorum has no leader"
fi
if port_open "$KAFKA_HOST_PORT"; then
  pass kafka "host listener 127.0.0.1:$KAFKA_HOST_PORT reachable (advertised as localhost:$KAFKA_HOST_PORT)"
else
  fail kafka "host listener 127.0.0.1:$KAFKA_HOST_PORT not reachable"
fi

# --- SeaweedFS -------------------------------------------------------------------
section "SeaweedFS"
# Master, volume server and filer are internal-only; check them from inside.
for ep in "master|http://seaweedfs:9333/cluster/healthz" \
          "volume|http://seaweedfs:9340/status" \
          "filer|http://seaweedfs:8888/"; do
  name="${ep%%|*}"; url="${ep#*|}"
  if compose exec -T seaweedfs wget -q -O /dev/null "$url" >/dev/null 2>&1; then
    pass seaweedfs "$name endpoint reachable inside network ($url)"
  else
    fail seaweedfs "$name endpoint not reachable ($url)"
  fi
done

S3_URL="http://127.0.0.1:$S3_PORT"
code="$(curl -s -o /dev/null -w '%{http_code}' "$S3_URL/healthz" 2>/dev/null)"
if [ "$code" = "200" ]; then
  pass seaweedfs "S3 gateway health endpoint $S3_URL/healthz -> 200"
else
  fail seaweedfs "S3 gateway health endpoint $S3_URL/healthz -> ${code:-no response}"
fi

# Security: anonymous S3 requests must be denied.
code="$(curl -s -o /dev/null -w '%{http_code}' "$S3_URL/" 2>/dev/null)"
if [ "$code" = "403" ]; then
  pass seaweedfs "anonymous S3 request denied (403)"
else
  fail seaweedfs "anonymous S3 request not denied (HTTP ${code:-no response})"
fi

# Authenticated round trip: create bucket, put, get, delete, remove bucket.
if ! curl --help all 2>/dev/null | grep -q -- '--aws-sigv4'; then
  fail seaweedfs "host curl lacks --aws-sigv4 (curl >= 7.75 needed for the S3 round-trip check)"
else
  s3() { curl -s --aws-sigv4 "aws:amz:us-east-1:s3" --user "$S3_ACCESS_KEY:$S3_SECRET_KEY" "$@"; }
  bucket="teambrain-infra-check-$$"
  payload="teambrain infra check $(date +%s)"
  ok=1
  [ "$(s3 -o /dev/null -w '%{http_code}' -X PUT "$S3_URL/$bucket")" = "200" ] || ok=0
  [ $ok = 1 ] && { [ "$(s3 -o /dev/null -w '%{http_code}' -X PUT --data-binary "$payload" \
      -H 'Content-Type: text/plain' "$S3_URL/$bucket/check.txt")" = "200" ] || ok=0; }
  [ $ok = 1 ] && { [ "$(s3 "$S3_URL/$bucket/check.txt")" = "$payload" ] || ok=0; }
  # Always clean up, even if an earlier step failed.
  s3 -o /dev/null -X DELETE "$S3_URL/$bucket/check.txt" >/dev/null 2>&1
  s3 -o /dev/null -X DELETE "$S3_URL/$bucket" >/dev/null 2>&1
  if [ $ok = 1 ]; then
    pass seaweedfs "authenticated S3 round trip (create bucket, put, get, delete) on $S3_URL"
  else
    fail seaweedfs "authenticated S3 round trip failed on $S3_URL (check SEAWEEDFS_S3_* in .env)"
  fi
fi

# --- Result ------------------------------------------------------------------------
echo
if [ "$FAILURES" -eq 0 ]; then
  echo "RESULT: PASS (all checks passed)"
  exit 0
fi
echo "RESULT: FAIL ($FAILURES check(s) failed)"
exit 1
