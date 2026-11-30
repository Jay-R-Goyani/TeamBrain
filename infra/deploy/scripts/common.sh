# shellcheck shell=sh
# Shared settings for the deploy scripts: run them from anywhere.
ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
DEPLOY="$ROOT/infra/deploy"
ENV_FILE="${ENV_FILE:-$DEPLOY/.env}"
[ -f "$ENV_FILE" ] || { echo "No $ENV_FILE (cp infra/deploy/.env.example infra/deploy/.env)" >&2; exit 1; }
COMPOSE="docker compose -f $DEPLOY/docker-compose.yml --env-file $ENV_FILE"
env_value() { grep -E "^$1=" "$ENV_FILE" | tail -1 | cut -d= -f2-; }
