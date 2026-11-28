#!/usr/bin/env bash
# Prints an access token for the admin API (client credentials of teambrain-admin-cli).
# Usage: TOKEN=$(make -s admin-token); curl -H "Authorization: Bearer $TOKEN" ...

set -eu

root="$(cd "$(dirname "$0")/../../.." && pwd)"
env_get() { grep -E "^$1=" "$root/.env" 2>/dev/null | tail -n 1 | cut -d= -f2- | tr -d '"'; }

port="$(env_get KEYCLOAK_HOST_PORT)"
secret="$(env_get TEAMBRAIN_ADMIN_CLIENT_SECRET)"
if [ -z "$secret" ]; then
  echo "TEAMBRAIN_ADMIN_CLIENT_SECRET is not set in .env (see .env.example), then run make seed" >&2
  exit 1
fi
response="$(curl -s "http://localhost:${port:-18080}/realms/teambrain/protocol/openid-connect/token" \
  --data-urlencode grant_type=client_credentials --data-urlencode client_id=teambrain-admin-cli \
  --data-urlencode "client_secret=$secret")"
token="$(printf '%s' "$response" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("access_token",""))')"
if [ -z "$token" ]; then
  echo "Keycloak didn't issue a token (is it running, and has make seed created the client?)" >&2
  exit 1
fi
printf '%s\n' "$token"
