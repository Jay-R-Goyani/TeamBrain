"""Pushes generated users and groups into Keycloak and checks they match.

Uses the admin REST API with the bootstrap admin from .env. Standard library only.
"""

from __future__ import annotations

import json
import urllib.error
import urllib.parse
import urllib.request


class KeycloakError(RuntimeError):
    pass


class Keycloak:
    def __init__(self, base_url: str, realm: str, username: str, password: str):
        self.base = base_url.rstrip("/")
        self.realm = realm
        self.token = self._token(username, password)

    def _token(self, username: str, password: str) -> str:
        data = urllib.parse.urlencode(
            {"grant_type": "password", "client_id": "admin-cli", "username": username, "password": password}
        ).encode()
        try:
            with urllib.request.urlopen(
                f"{self.base}/realms/master/protocol/openid-connect/token", data, timeout=30
            ) as r:
                return json.load(r)["access_token"]
        except urllib.error.HTTPError as e:
            raise KeycloakError(
                f"admin login failed (HTTP {e.code}); check KC_BOOTSTRAP_ADMIN_* in .env"
            ) from None
        except urllib.error.URLError as e:
            raise KeycloakError(f"can't reach Keycloak at {self.base} ({e.reason}); is it running?") from None

    def _call(self, method: str, path: str, body=None):
        req = urllib.request.Request(
            f"{self.base}/admin/realms/{self.realm}{path}",
            method=method,
            data=None if body is None else json.dumps(body).encode(),
            headers={"Authorization": f"Bearer {self.token}", "Content-Type": "application/json"},
        )
        try:
            with urllib.request.urlopen(req, timeout=120) as r:
                raw = r.read()
                return json.loads(raw) if raw else None
        except urllib.error.HTTPError as e:
            detail = e.read().decode(errors="replace")[:300]
            raise KeycloakError(f"{method} {path} failed: HTTP {e.code} {detail}") from None

    def realm_exists(self) -> bool:
        try:
            self._call("GET", "")
            return True
        except KeycloakError as e:
            if "HTTP 404" in str(e):
                return False
            raise

    def partial_import(self, payload: dict) -> dict:
        return self._call("POST", "/partialImport", payload)

    def ensure_role(self, role: str, description: str) -> dict:
        try:
            return self._call("GET", f"/roles/{role}")
        except KeycloakError as e:
            if "HTTP 404" not in str(e):
                raise
        self._call("POST", "/roles", {"name": role, "description": description})
        return self._call("GET", f"/roles/{role}")

    def grant_role(self, user_id: str, role: dict) -> None:
        self._call("POST", f"/users/{user_id}/role-mappings/realm", [role])

    def ensure_admin_client(self, client_id: str, secret: str, role: str = "teambrain-admin") -> None:
        """Service-account client whose tokens carry the admin role (for the core admin API)."""
        role_rep = self.ensure_role(role, "TeamBrain administrators")
        rep = {
            "clientId": client_id,
            "enabled": True,
            "publicClient": False,
            "serviceAccountsEnabled": True,
            "standardFlowEnabled": False,
            "directAccessGrantsEnabled": False,
            "secret": secret,
        }
        found = self._call("GET", f"/clients?clientId={urllib.parse.quote(client_id)}")
        if found:
            self._call("PUT", f"/clients/{found[0]['id']}", {**found[0], **rep})
            uuid = found[0]["id"]
        else:
            self._call("POST", "/clients", rep)
            uuid = self._call("GET", f"/clients?clientId={urllib.parse.quote(client_id)}")[0]["id"]
        account = self._call("GET", f"/clients/{uuid}/service-account-user")
        self.grant_role(account["id"], role_rep)

    def ensure_tenant_claim(self, client_id: str = "teambrain-web") -> None:
        """Declares the user attribute "tenant" (only admins may see or change it) and maps it into
        a "tenant" claim on the web client's tokens. Users can't edit it through the account API."""
        profile = self._call("GET", "/users/profile")
        if not any(a.get("name") == "tenant" for a in profile.get("attributes", [])):
            profile.setdefault("attributes", []).append(
                {
                    "name": "tenant",
                    "displayName": "Tenant",
                    "multivalued": False,
                    "permissions": {"view": ["admin"], "edit": ["admin"]},
                }
            )
            self._call("PUT", "/users/profile", profile)
        client = self._call("GET", f"/clients?clientId={urllib.parse.quote(client_id)}")[0]
        mappers = self._call("GET", f"/clients/{client['id']}/protocol-mappers/models")
        if not any(m.get("name") == "tenant" for m in mappers):
            self._call(
                "POST",
                f"/clients/{client['id']}/protocol-mappers/models",
                {
                    "name": "tenant",
                    "protocol": "openid-connect",
                    "protocolMapper": "oidc-usermodel-attribute-mapper",
                    "config": {
                        "user.attribute": "tenant",
                        "claim.name": "tenant",
                        "jsonType.label": "String",
                        "access.token.claim": "true",
                        "id.token.claim": "true",
                        "userinfo.token.claim": "true",
                    },
                },
            )

    def ensure_dev_password_client(self, client_id: str = "teambrain-dev") -> None:
        """Development only: a public client that accepts username + password directly, so scripts
        and end-to-end tests can get a user's token without a browser. Same tenant claim."""
        rep = {
            "clientId": client_id,
            "name": "TeamBrain dev scripts (password grant, local only)",
            "enabled": True,
            "publicClient": True,
            "standardFlowEnabled": False,
            "directAccessGrantsEnabled": True,
        }
        found = self._call("GET", f"/clients?clientId={urllib.parse.quote(client_id)}")
        if found:
            self._call("PUT", f"/clients/{found[0]['id']}", {**found[0], **rep})
        else:
            self._call("POST", "/clients", rep)
        self.ensure_tenant_claim(client_id)

    def ensure_mcp_client(self, client_id: str = "teambrain-mcp") -> None:
        """Public client for apps/mcp-server: the OAuth 2.0 device authorization grant only (no
        browser redirect, no password grant, no secret). Same tenant claim as the web client."""
        rep = {
            "clientId": client_id,
            "name": "TeamBrain MCP server (device sign-in)",
            "enabled": True,
            "publicClient": True,
            "standardFlowEnabled": False,
            "implicitFlowEnabled": False,
            "directAccessGrantsEnabled": False,
            "serviceAccountsEnabled": False,
        }
        device_grant = {"oauth2.device.authorization.grant.enabled": "true"}
        found = self._call("GET", f"/clients?clientId={urllib.parse.quote(client_id)}")
        if found:
            attributes = {**found[0].get("attributes", {}), **device_grant}
            self._call("PUT", f"/clients/{found[0]['id']}", {**found[0], **rep, "attributes": attributes})
        else:
            self._call("POST", "/clients", {**rep, "attributes": device_grant})
        self.ensure_tenant_claim(client_id)

    def ensure_worker_client(self, client_id: str, secret: str, role: str = "teambrain-worker") -> None:
        """Service-account client of the Python workers (core's internal API). Same shape as the admin
        client: confidential, client credentials only, its service account holds the role."""
        self.ensure_role(role, "TeamBrain background workers (internal API)")
        self.ensure_admin_client(client_id, secret, role)

    def set_password(self, user_id: str, password: str) -> None:
        self._call(
            "PUT",
            f"/users/{user_id}/reset-password",
            {"type": "password", "value": password, "temporary": False},
        )

    def users(self) -> list[dict]:
        return self._call("GET", "/users?briefRepresentation=true&max=10000")

    def user_groups(self, user_id: str) -> list[str]:
        return sorted(g["path"] for g in self._call("GET", f"/users/{user_id}/groups?max=1000"))

    def group_paths(self) -> list[str]:
        out = []

        def walk(groups):
            for g in groups:
                out.append(g["path"])
                if g.get("subGroupCount", 0) or g.get("subGroups"):
                    subs = g.get("subGroups") or self._call("GET", f"/groups/{g['id']}/children?max=1000")
                    walk(subs)

        walk(self._call("GET", "/groups?max=1000&briefRepresentation=false"))
        return sorted(out)


def expected_memberships(partial_import: dict) -> dict[str, list[str]]:
    return {u["id"]: sorted(u["groups"]) for u in partial_import["users"]}


def expected_group_paths(partial_import: dict) -> list[str]:
    out = []

    def walk(groups):
        for g in groups:
            out.append(g["path"])
            walk(g.get("subGroups", []))

    walk(partial_import["groups"])
    return sorted(out)
