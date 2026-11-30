#!/bin/sh
# First start only: Keycloak's own database next to TeamBrain's.
set -eu
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<SQL
CREATE DATABASE ${KEYCLOAK_DB:-keycloak};
SQL
