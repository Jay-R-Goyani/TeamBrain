#!/usr/bin/env bash
# Prints an access token for an Kayzen user (local development; needs TEAMBRAIN_DEMO_PASSWORD and
# `make seed`). Usage: user-token.sh <email>
set -euo pipefail
cd "$(dirname "$0")/../../.."
[ -f .env ] || { echo "no .env" >&2; exit 1; }
email="${1:?usage: user-token.sh <email>}"
password="$(grep -E '^TEAMBRAIN_DEMO_PASSWORD=' .env | cut -d= -f2-)"
port="$(grep -E '^KEYCLOAK_HOST_PORT=' .env | cut -d= -f2-)"
[ -n "$password" ] || { echo "TEAMBRAIN_DEMO_PASSWORD is not set in .env" >&2; exit 1; }
curl -fsS "http://localhost:${port:-18080}/realms/teambrain/protocol/openid-connect/token" \
  -d grant_type=password -d client_id=teambrain-dev --data-urlencode "username=$email" \
  --data-urlencode "password=$password" | python3 -c 'import json,sys; print(json.load(sys.stdin)["access_token"])'
