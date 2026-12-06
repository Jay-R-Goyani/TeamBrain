"""Keycloak seeding against an in-memory stand-in for the admin REST API (no network)."""

from kayzen_gen.keycloak import Keycloak


class FakeAdminApi(Keycloak):
    """Records calls and keeps just enough state: clients, their mappers and the user profile."""

    def __init__(self, clients=None):
        self.calls = []
        self.clients = {c["clientId"]: c for c in clients or []}
        self.mappers = {}
        self.profile = {"attributes": []}

    def _call(self, method, path, body=None):
        self.calls.append((method, path, body))
        if path == "/users/profile":
            if method == "PUT":
                self.profile = body
            return self.profile
        if method == "GET" and path.startswith("/clients?clientId="):
            client_id = path.split("=", 1)[1]
            return [self.clients[client_id]] if client_id in self.clients else []
        if method == "POST" and path == "/clients":
            self.clients[body["clientId"]] = {**body, "id": f"uuid-{body['clientId']}"}
            return None
        if method == "PUT" and path.startswith("/clients/"):
            self.clients[body["clientId"]] = body
            return None
        if path.endswith("/protocol-mappers/models"):
            mappers = self.mappers.setdefault(path, [])
            if method == "POST":
                mappers.append(body)
            return mappers
        raise AssertionError(f"unexpected call {method} {path}")


def test_mcp_client_is_public_device_grant_only_with_the_tenant_claim():
    kc = FakeAdminApi()
    kc.ensure_mcp_client()
    client = kc.clients["teambrain-mcp"]
    assert client["publicClient"] is True
    assert client["attributes"] == {"oauth2.device.authorization.grant.enabled": "true"}
    # no browser redirect flow, no password grant, no secret-holding service account
    assert not client["standardFlowEnabled"]
    assert not client["implicitFlowEnabled"]
    assert not client["directAccessGrantsEnabled"]
    assert not client["serviceAccountsEnabled"]
    assert "secret" not in client
    mappers = kc.mappers["/clients/uuid-teambrain-mcp/protocol-mappers/models"]
    assert [m["config"]["claim.name"] for m in mappers] == ["tenant"]


def test_mcp_client_seeding_is_idempotent_and_keeps_other_attributes():
    existing = {
        "id": "uuid-teambrain-mcp",
        "clientId": "teambrain-mcp",
        "publicClient": True,
        "directAccessGrantsEnabled": True,
        "attributes": {"oauth2.device.authorization.grant.enabled": "false", "frontchannel.logout": "1"},
    }
    kc = FakeAdminApi([existing])
    kc.ensure_mcp_client()
    kc.ensure_mcp_client()
    client = kc.clients["teambrain-mcp"]
    assert client["attributes"] == {
        "oauth2.device.authorization.grant.enabled": "true",
        "frontchannel.logout": "1",
    }
    assert client["directAccessGrantsEnabled"] is False
    assert not any(method == "POST" and path == "/clients" for method, path, _ in kc.calls)
    assert len(kc.mappers["/clients/uuid-teambrain-mcp/protocol-mappers/models"]) == 1
