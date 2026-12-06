from kayzen_gen.keycloak import Keycloak, KeycloakError


class FakeKeycloak(Keycloak):
    """The admin REST API in memory: roles, clients and their service-account role mappings."""

    def __init__(self):  # no login
        self.base, self.realm = "http://kc.test", "teambrain"
        self.roles: dict[str, dict] = {}
        self.clients: dict[str, dict] = {}
        self.granted: dict[str, list[str]] = {}

    def _call(self, method, path, body=None):
        if method == "GET" and path.startswith("/roles/"):
            name = path.removeprefix("/roles/")
            if name not in self.roles:
                raise KeycloakError(f"GET {path} failed: HTTP 404")
            return self.roles[name]
        if method == "POST" and path == "/roles":
            self.roles[body["name"]] = dict(body)
            return None
        if method == "GET" and path.startswith("/clients?clientId="):
            client_id = path.split("=", 1)[1]
            return [c for c in self.clients.values() if c["clientId"] == client_id]
        if method == "POST" and path == "/clients":
            self.clients[f"uuid-{body['clientId']}"] = {**body, "id": f"uuid-{body['clientId']}"}
            return None
        if method == "PUT" and path.startswith("/clients/"):
            self.clients[path.removeprefix("/clients/")] = body
            return None
        if method == "GET" and path.endswith("/service-account-user"):
            return {"id": "sa-" + path.split("/")[2]}
        if method == "POST" and path.endswith("/role-mappings/realm"):
            user = path.split("/")[2]
            self.granted.setdefault(user, []).extend(r["name"] for r in body)
            return None
        raise AssertionError(f"unexpected call {method} {path}")


def test_worker_client_is_a_confidential_service_account_with_the_worker_role():
    kc = FakeKeycloak()
    kc.ensure_worker_client("teambrain-worker", "s3cret-for-test")
    client = kc.clients["uuid-teambrain-worker"]
    assert client["publicClient"] is False
    assert client["serviceAccountsEnabled"] is True
    # client credentials only: no browser sign-in, no password grant
    assert client["standardFlowEnabled"] is False
    assert client["directAccessGrantsEnabled"] is False
    assert client["secret"] == "s3cret-for-test"
    assert kc.granted["sa-uuid-teambrain-worker"] == ["teambrain-worker"]
    assert kc.roles["teambrain-worker"]["description"].startswith("TeamBrain background workers")
    # not the platform admin role
    assert "teambrain-admin" not in kc.roles


def test_worker_client_registration_is_idempotent_and_updates_the_secret():
    kc = FakeKeycloak()
    kc.ensure_worker_client("teambrain-worker", "first")
    kc.ensure_worker_client("teambrain-worker", "second")
    assert [c["clientId"] for c in kc.clients.values()] == ["teambrain-worker"]
    assert kc.clients["uuid-teambrain-worker"]["secret"] == "second"
    assert len(kc.roles) == 1
