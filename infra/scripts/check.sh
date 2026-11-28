#!/usr/bin/env bash
# Checks that the local stack actually works, not just that containers are up.
# Exits non-zero if anything fails. Needs bash 3.2+ (macOS default) and curl 7.75+.

set -u

root="$(cd "$(dirname "$0")/../.." && pwd)"
env_file="$root/.env"
failures=0

pass() { printf '  [PASS] %-10s %s\n' "$1" "$2"; }
fail() { printf '  [FAIL] %-10s %s\n' "$1" "$2"; failures=$((failures + 1)); }

# check <service> <description> <command...>
check() {
  local svc="$1" desc="$2"; shift 2
  if "$@" >/dev/null 2>&1; then pass "$svc" "$desc"; else fail "$svc" "$desc"; fi
}

die() { fail "$1" "$2"; echo; echo "RESULT: FAIL"; exit 1; }

dc() { docker compose --env-file "$env_file" -f "$root/infra/docker-compose.yml" "$@"; }

# read a value from .env without sourcing it
env_get() {
  local v
  v="$(grep -E "^$1=" "$env_file" 2>/dev/null | tail -n 1 | cut -d= -f2-)"
  v="${v%\"}"; v="${v#\"}"
  printf '%s' "${v:-$2}"
}

port_open() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }

echo "TeamBrain infrastructure check"
echo
echo "Tooling"
command -v docker >/dev/null 2>&1 || die docker "docker not found on PATH"
pass docker "docker $(docker version --format '{{.Client.Version}}' 2>/dev/null)"
docker info >/dev/null 2>&1 || die docker "can't reach the Docker daemon (is Docker running?)"
pass docker "daemon reachable"
docker compose version >/dev/null 2>&1 || die compose "docker compose v2 not available"
pass compose "compose $(docker compose version --short 2>/dev/null)"
[ -f "$env_file" ] || die config ".env missing, run: cp .env.example .env"
dc config --quiet 2>/dev/null || die config "compose config invalid, run: make infra-config"
pass config ".env and compose file valid"

pg_db="$(env_get POSTGRES_DB)"
pg_user="$(env_get POSTGRES_USER)"
pg_port="$(env_get POSTGRES_HOST_PORT 15432)"
redis_port="$(env_get REDIS_HOST_PORT 16379)"
kafka_port="$(env_get KAFKA_HOST_PORT 19092)"
s3_url="http://127.0.0.1:$(env_get SEAWEEDFS_S3_HOST_PORT 18333)"
s3_auth="$(env_get SEAWEEDFS_S3_ACCESS_KEY):$(env_get SEAWEEDFS_S3_SECRET_KEY)"
kc_url="http://127.0.0.1:$(env_get KEYCLOAK_HOST_PORT 18080)"

# A running container isn't necessarily usable, so require "healthy" too.
echo
echo "Containers"
for svc in postgres redis kafka seaweedfs keycloak; do
  id="$(dc ps --all -q "$svc" 2>/dev/null)"
  if [ -z "$id" ]; then
    fail "$svc" "no container (run: make infra-up)"
    continue
  fi
  status="$(docker inspect -f '{{.State.Status}}/{{if .State.Health}}{{.State.Health.Status}}{{end}}' "$id")"
  if [ "$status" = "running/healthy" ]; then
    pass "$svc" "running, healthy"
  else
    fail "$svc" "$status (see: make infra-logs SERVICE=$svc)"
  fi
done

echo
echo "PostgreSQL"
psql_q() { dc exec -T postgres psql -U "$pg_user" -d "$pg_db" -tAc "$1" 2>/dev/null | tr -d '[:space:]'; }
check postgres "pg_isready" dc exec -T postgres pg_isready -U "$pg_user" -d "$pg_db"
check postgres "SELECT 1 as $pg_user" test "$(psql_q 'SELECT 1')" = 1
vector="$(psql_q "SELECT default_version FROM pg_available_extensions WHERE name = 'vector'")"
check postgres "pgvector available (${vector:-?}, not enabled yet)" test -n "$vector"
check postgres "localhost:$pg_port open" port_open "$pg_port"

echo
echo "Redis"
check redis "PING with password" test "$(dc exec -T redis redis-cli ping 2>/dev/null | tr -d '[:space:]')" = PONG
noauth="$(dc exec -T -e REDISCLI_AUTH= redis redis-cli ping 2>/dev/null)"
check redis "PING without password is rejected" grep -q NOAUTH <<<"$noauth"
check redis "localhost:$redis_port open" port_open "$redis_port"

echo
echo "Kafka"
check kafka "broker answers on kafka:9092" \
  dc exec -T kafka /opt/kafka/bin/kafka-broker-api-versions.sh --bootstrap-server kafka:9092
leader="$(dc exec -T kafka /opt/kafka/bin/kafka-metadata-quorum.sh --bootstrap-server kafka:9092 \
  describe --status 2>/dev/null | awk -F: '/^LeaderId/ {gsub(/[[:space:]]/, "", $2); print $2}')"
check kafka "controller quorum has a leader (${leader:-none})" test -n "$leader" -a "$leader" != -1
check kafka "localhost:$kafka_port open" port_open "$kafka_port"

echo
echo "SeaweedFS"
# master/volume/filer aren't published, so check them from inside the container
check seaweedfs "master up"  dc exec -T seaweedfs wget -q -O /dev/null http://seaweedfs:9333/cluster/healthz
check seaweedfs "volume up"  dc exec -T seaweedfs wget -q -O /dev/null http://seaweedfs:9340/status
check seaweedfs "filer up"   dc exec -T seaweedfs wget -q -O /dev/null http://seaweedfs:8888/
http_code() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
check seaweedfs "S3 healthz on $s3_url" test "$(http_code "$s3_url/healthz")" = 200
check seaweedfs "anonymous S3 request is denied" test "$(http_code "$s3_url/")" = 403

if curl --help all 2>/dev/null | grep -q -- --aws-sigv4; then
  s3() { curl -s --aws-sigv4 "aws:amz:us-east-1:s3" --user "$s3_auth" "$@"; }
  bucket="infra-check-$$"
  body="hello $(date +%s)"
  s3_roundtrip() {
    [ "$(s3 -o /dev/null -w '%{http_code}' -X PUT "$s3_url/$bucket")" = 200 ] &&
    [ "$(s3 -o /dev/null -w '%{http_code}' -X PUT --data-binary "$body" "$s3_url/$bucket/a.txt")" = 200 ] &&
    [ "$(s3 "$s3_url/$bucket/a.txt")" = "$body" ]
  }
  check seaweedfs "S3 put/get with credentials from .env" s3_roundtrip
  s3 -o /dev/null -X DELETE "$s3_url/$bucket/a.txt"
  s3 -o /dev/null -X DELETE "$s3_url/$bucket"
else
  fail seaweedfs "curl is too old for --aws-sigv4 (need 7.75+), skipped S3 round trip"
fi

echo
echo "Keycloak"
check keycloak "realm 'teambrain' is served" \
  test "$(http_code "$kc_url/realms/teambrain/.well-known/openid-configuration")" = 200
kc_login() {
  [ "$(curl -s -o /dev/null -w '%{http_code}' "$kc_url/realms/master/protocol/openid-connect/token" \
    --data-urlencode grant_type=password --data-urlencode client_id=admin-cli \
    --data-urlencode "username=$(env_get KC_BOOTSTRAP_ADMIN_USERNAME)" \
    --data-urlencode "password=$(env_get KC_BOOTSTRAP_ADMIN_PASSWORD)")" = 200 ]
}
check keycloak "admin login with credentials from .env" kc_login

echo
if [ "$failures" -eq 0 ]; then
  echo "RESULT: PASS (all checks passed)"
  exit 0
fi
echo "RESULT: FAIL ($failures check(s) failed)"
exit 1
