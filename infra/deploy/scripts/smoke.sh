#!/bin/sh
# Checks a running stack end to end over its public URLs: TLS, web app, API health, sign-in
# discovery, security headers, and that the API refuses anonymous calls.
set -eu
. "$(dirname "$0")/common.sh"
APP="https://$(env_value TEAMBRAIN_DOMAIN)$(env_value PUBLIC_PORT_SUFFIX)"
AUTH="https://$(env_value AUTH_DOMAIN)$(env_value PUBLIC_PORT_SUFFIX)"
# a rehearsal uses Caddy's internal CA; real certificates verify normally
CURL="curl -sS --max-time 20"
[ "$(env_value TLS_ISSUER)" = "internal" ] && CURL="$CURL -k"
fail=0
check() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; fail=1; fi; }
check "web app served"            "$CURL -o /dev/null -w '%{http_code}' $APP/ | grep -q 200"
check "runtime config served"     "$CURL $APP/config.js | grep -q oidcAuthority"
check "CSP and frame headers"     "$CURL -I $APP/ | grep -qi 'content-security-policy' && $CURL -I $APP/ | grep -qi 'x-frame-options: DENY'"
check "HSTS"                      "$CURL -I $APP/ | grep -qi 'strict-transport-security'"
check "API answers through proxy" "$CURL $APP/api/v1/ping | grep -q ."
check "API refuses anonymous"     "$CURL -o /dev/null -w '%{http_code}' $APP/api/v1/me | grep -q 401"
check "API docs off"              "$COMPOSE exec -T core bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080 && printf \"GET /v3/api-docs HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n\" >&3 && head -1 <&3' | grep -qv ' 200'"
check "OIDC discovery"            "$CURL $AUTH/realms/teambrain/.well-known/openid-configuration | grep -q '\"issuer\":\"$AUTH/realms/teambrain\"'"
check "Keycloak console hidden"   "$CURL -o /dev/null -w '%{http_code}' $AUTH/admin/ | grep -q 404"
check "core healthy"              "$COMPOSE exec -T core bash -c 'exec 3<>/dev/tcp/127.0.0.1/8081 && printf \"GET /actuator/health/readiness HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n\" >&3 && grep -q UP <&3'"
check "metrics on management port" "$COMPOSE exec -T core bash -c 'exec 3<>/dev/tcp/127.0.0.1/8081 && printf \"GET /actuator/prometheus HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n\" >&3 && grep -q teambrain_ <&3'"
check "metrics not public"        "! $CURL $APP/actuator/prometheus | grep -q teambrain_ && ! $CURL $APP/api/actuator/prometheus | grep -q teambrain_"
exit $fail
