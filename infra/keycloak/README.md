# Keycloak (local development)

Keycloak 26.8 runs in the Compose stack as the identity provider TeamBrain will use from M2.
In M1 it only holds the Kayzen users and groups; the core app doesn't authenticate against it yet.

| | |
|-|-|
| Admin console | http://localhost:18080 (bound to 127.0.0.1) |
| Admin login | `KC_BOOTSTRAP_ADMIN_USERNAME` / `KC_BOOTSTRAP_ADMIN_PASSWORD` from `.env` (dev placeholders) |
| Realm | `teambrain` |
| Issuer | `http://localhost:18080/realms/teambrain` |
| Storage | `start-dev` with the embedded dev-file database in the `teambrain-keycloak-data` volume |
| Memory | ~650 MB (heap capped at 512 MB); the heaviest service in the stack |

## Realm file

[`teambrain-realm.json`](teambrain-realm.json) is imported on the **first** start (`--import-realm`
skips realms that already exist). It defines:

- realm `teambrain`: no self-registration, login with email, brute-force protection,
  SSL required for external requests;
- client **`teambrain-web`**: public client for the future web app, authorization code flow with
  PKCE (S256), direct-access grants off, redirect URIs for localhost dev ports, and a `groups`
  claim (full group paths like `/eng/eng-payments`).
- client **`teambrain-mcp`**: public client for the [MCP server](../../apps/mcp-server/README.md),
  OAuth 2.0 device authorization grant only (no redirect flow, no password grant, no secret), and
  the `tenant` claim. `make seed` adds it to realms imported before it existed.

No roles yet; none are needed until authorization lands. Changing the realm file has no effect
on an existing volume; re-create Keycloak's data with `make infra-reset` (deletes all local
data) or apply the change in the console.

## Users and groups

Not in the realm file: `make seed` pushes them from the generated Kayzen data with the admin
REST API's **partial import** (`ifResourceExists: OVERWRITE`), so it's idempotent.

- Each Keycloak user has the **same id as the Postgres `app_user` row** (and that id is stored
  as `app_user.idp_subject`), so tokens map straight to TeamBrain users.
- Groups are nested exactly like Postgres: `/eng/eng-payments`, `/eng/security`, ...
  Group names are the group keys; the display name is in the `display_name` attribute.
- Users get no passwords. To log in as one locally, set a temporary password in the admin console.
- `make kayzen-verify` compares users, groups, nesting and every user's memberships across the
  generated data, Postgres and Keycloak.

Users removed from the dataset are not deleted from Keycloak by the partial import.

## Not production configuration

Dev mode, HTTP, embedded database, bootstrap admin from `.env`. A real deployment needs
production mode with a proper database, TLS, a hostname, and admin credentials from a secret store.
