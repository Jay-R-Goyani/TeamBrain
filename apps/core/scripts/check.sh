#!/usr/bin/env bash
# Smoke test for a running core app (start it with `make app-run` first).
# Override the target with APP_URL or SERVER_PORT.

set -u

url="${APP_URL:-http://127.0.0.1:${SERVER_PORT:-8080}}"
failures=0

# expect <description> <method> <path> <status> <text the body should contain>
expect() {
  local res status body
  res="$(curl -s -m 5 -X "$2" -w '\n%{http_code}' "$url$3")"
  status="${res##*$'\n'}"
  body="${res%$'\n'*}"
  if [ "$status" = "$4" ] && [[ "$body" == *"$5"* ]]; then
    printf '  [PASS] %s\n' "$1"
  else
    printf '  [FAIL] %s (%s %s -> %s: %.100s)\n' "$1" "$2" "$3" "${status:-no response}" "$body"
    failures=$((failures + 1))
  fi
}

echo "Checking $url"

if ! curl -s -m 5 -o /dev/null "$url/actuator/health"; then
  echo "  [FAIL] app not reachable (start it with: make app-run)"
  echo; echo "RESULT: FAIL"
  exit 1
fi

expect "ping"                         GET  /api/v1/ping               200 '"status":"ok"'
expect "health"                       GET  /actuator/health           200 '"status":"UP"'
expect "liveness"                     GET  /actuator/health/liveness  200 '"status":"UP"'
expect "readiness"                    GET  /actuator/health/readiness 200 '"status":"UP"'
expect "wrong method gives 405"       POST /api/v1/ping               405 '"title":"Method Not Allowed"'
expect "anonymous API call is refused" GET /api/v1/does-not-exist     401 ''
expect "admin API needs a token"      GET  "/api/v1/admin/connectors?tenant=kayzen" 401 ''
expect "/actuator/env is not open"    GET  /actuator/env              401 ''
expect "permission debug needs a token" GET "/api/v1/admin/permissions/status?tenant=kayzen" 401 ''
expect "audit log needs a token"      GET  "/api/v1/admin/audit?tenant=kayzen" 401 ''

if curl -s -m 5 "$url/actuator/health" | grep -q '"components"'; then
  printf '  [FAIL] health exposes component details\n'
  failures=$((failures + 1))
else
  printf '  [PASS] health hides component details\n'
fi

echo
if [ "$failures" -eq 0 ]; then
  echo "RESULT: PASS (all checks passed)"
  exit 0
fi
echo "RESULT: FAIL ($failures check(s) failed)"
exit 1
