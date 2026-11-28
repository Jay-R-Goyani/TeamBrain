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

    def ensure_admin_client(self, client_id: str, secret: str, role: str = "teambrain-admin") -> None:
        """Service-account client whose tokens carry the admin role (for the core admin API)."""
        try:
            self._call("GET", f"/roles/{role}")
        except KeycloakError as e:
            if "HTTP 404" not in str(e):
                raise
            self._call("POST", "/roles", {"name": role, "description": "TeamBrain administrators"})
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
        role_rep = self._call("GET", f"/roles/{role}")
        self._call("POST", f"/users/{account['id']}/role-mappings/realm", [role_rep])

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
