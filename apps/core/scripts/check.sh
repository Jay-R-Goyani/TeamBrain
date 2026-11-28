#!/usr/bin/env bash
# Smoke-check a RUNNING TeamBrain core application (M1-C).
# Start it first with `make app-run` (in another terminal).
#
# Usage: apps/core/scripts/check.sh   (or: make app-check)
# Env:   APP_URL (default http://127.0.0.1:${SERVER_PORT:-8080})
# Exit code: 0 if every check passes, 1 otherwise.

set -u

APP_URL="${APP_URL:-http://127.0.0.1:${SERVER_PORT:-8080}}"
FAILURES=0
pass() { printf '  [PASS] %s\n' "$1"; }
fail() { printf '  [FAIL] %s\n' "$1"; FAILURES=$((FAILURES + 1)); }

# check <description> <method> <path> <expected status> <expected body fragment>
check() {
  local desc="$1" method="$2" path="$3" want_status="$4" want_body="$5" body status
  body="$(curl -s -m 5 -X "$method" -w '\n%{http_code}' "$APP_URL$path" 2>/dev/null)"
  status="${body##*$'\n'}"; body="${body%$'\n'*}"
  if [ "$status" = "$want_status" ] && [[ "$body" == *"$want_body"* ]]; then
    pass "$desc ($method $path -> $status)"
  else
    fail "$desc ($method $path -> ${status:-no response}, body: ${body:0:120})"
  fi
}

echo "TeamBrain core check against $APP_URL"

if ! curl -s -m 5 -o /dev/null "$APP_URL/actuator/health" 2>/dev/null; then
  fail "application not reachable at $APP_URL (start it with: make app-run)"
  echo; echo "RESULT: FAIL"; exit 1
fi

check "API foundation endpoint responds"        GET  /api/v1/ping                200 '"status":"ok"'
check "health is UP"                            GET  /actuator/health            200 '"status":"UP"'
check "liveness probe is UP"                    GET  /actuator/health/liveness   200 '"status":"UP"'
check "readiness probe is UP"                   GET  /actuator/health/readiness  200 '"status":"UP"'
check "health hides component details"          GET  /actuator/health            200 '"groups"'
check "unknown API path -> 404 problem detail"  GET  /api/v1/does-not-exist      404 '"title":"Not Found"'
check "wrong method -> 405 problem detail"      POST /api/v1/ping                405 '"title":"Method Not Allowed"'
check "env endpoint is not exposed"             GET  /actuator/env               404 '"status":404'

# Health must never include component details.
if curl -s -m 5 "$APP_URL/actuator/health" | grep -q '"components"'; then
  fail "health response exposes components"
else
  pass "health response has no components/details"
fi

echo
if [ "$FAILURES" -eq 0 ]; then echo "RESULT: PASS (all checks passed)"; exit 0; fi
echo "RESULT: FAIL ($FAILURES check(s) failed)"; exit 1
