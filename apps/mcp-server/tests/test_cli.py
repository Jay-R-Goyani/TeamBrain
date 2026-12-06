"""`login` / `logout` end to end against fake Keycloak and core, and settings."""

from __future__ import annotations

import os
import stat
from pathlib import Path

import httpx
import pytest
import respx
from conftest import API, DISCOVERY, ISSUER, OIDC, http, run

from teambrain_mcp import cli
from teambrain_mcp.auth import CredentialStore, OAuthClient, StoredLogin
from teambrain_mcp.config import ConfigError, Settings, default_credentials_file

ME = {"tenant": "kayzen", "email": "aadi.naik@kayzen.tech", "displayName": "Aadi Naik", "workspaceName": "Kayzen"}


class NoWait(OAuthClient):
    async def poll_device_flow(self, device, sleep=None, monotonic=None):
        async def no_sleep(_):
            pass

        return await super().poll_device_flow(device, no_sleep)


def login(settings, me_response):
    out: list[str] = []

    async def go():
        with respx.mock() as mock:
            mock.get(f"{ISSUER}/.well-known/openid-configuration").respond(json=DISCOVERY)
            mock.post(f"{OIDC}/auth/device").respond(
                json={
                    "device_code": "dev-code",
                    "user_code": "WXYZ-1234",
                    "verification_uri": f"{ISSUER}/device",
                    "verification_uri_complete": f"{ISSUER}/device?user_code=WXYZ-1234",
                    "expires_in": 600,
                    "interval": 5,
                }
            )
            mock.post(f"{OIDC}/token").mock(
                side_effect=[
                    httpx.Response(400, json={"error": "authorization_pending"}),
                    httpx.Response(
                        200,
                        json={
                            "access_token": "user-access",
                            "expires_in": 300,
                            "refresh_token": "user-refresh",
                            "refresh_expires_in": 1800,
                        },
                    ),
                ]
            )
            me = mock.get(f"{API}/api/v1/me").mock(return_value=me_response)
            async with http() as auth_http:
                code = await cli.login_command(settings, out=out.append, oauth=NoWait(settings, auth_http))
            return code, me.calls.last.request

    code, me_request = run(go())
    return code, "\n".join(out), me_request


def test_login_prints_the_code_saves_the_sign_in_and_confirms_with_core(settings):
    code, out, me_request = login(settings, httpx.Response(200, json=ME))
    assert code == 0
    assert f"open {ISSUER}/device" in out and "WXYZ-1234" in out
    assert "Signed in to TeamBrain as Aadi Naik <aadi.naik@kayzen.tech> (Kayzen)." in out
    assert me_request.headers["authorization"] == "Bearer user-access"
    saved = CredentialStore(settings.credentials_file).load()
    assert saved == StoredLogin(ISSUER, "teambrain-mcp", "user-refresh", saved.refresh_expires_at)
    assert saved.refresh_expires_at is not None
    if os.name == "posix":
        assert stat.S_IMODE(settings.credentials_file.stat().st_mode) == 0o600


def test_login_says_so_when_core_does_not_accept_the_client(settings):
    code, out, _ = login(settings, httpx.Response(403, json={"detail": "no TeamBrain user for this token"}))
    assert code == 1 and "TEAMBRAIN_USER_CLIENTS" in out


def test_logout_revokes_the_session_and_deletes_the_file(settings):
    store = CredentialStore(settings.credentials_file)
    store.save(StoredLogin(ISSUER, "teambrain-mcp", "user-refresh", None))
    out: list[str] = []

    async def go():
        with respx.mock() as mock:
            mock.get(f"{ISSUER}/.well-known/openid-configuration").respond(json=DISCOVERY)
            revoke = mock.post(f"{OIDC}/revoke").respond(200)
            code = await cli.logout(settings, out=out.append)
            return code, revoke.calls.last.request.content.decode()

    code, body = run(go())
    assert code == 0 and "token=user-refresh" in body and "Signed out" in "\n".join(out)
    assert not settings.credentials_file.exists()


def test_logout_still_deletes_the_file_when_the_server_is_unreachable(settings):
    CredentialStore(settings.credentials_file).save(StoredLogin(ISSUER, "teambrain-mcp", "user-refresh", None))
    out: list[str] = []

    async def go():
        with respx.mock() as mock:
            mock.get(f"{ISSUER}/.well-known/openid-configuration").mock(side_effect=httpx.ConnectError("down"))
            return await cli.logout(settings, out=out.append)

    assert run(go()) == 1
    assert not settings.credentials_file.exists() and "Couldn't end the session" in "\n".join(out)


def test_logout_when_not_signed_in(settings):
    out: list[str] = []
    with respx.mock():
        assert run(cli.logout(settings, out=out.append)) == 0
    assert out == ["Not signed in."]


def test_settings_defaults_and_overrides(tmp_path):
    defaults = Settings.from_env({})
    assert defaults.api_url == "http://localhost:8080"
    assert defaults.issuer == "http://localhost:18080/realms/teambrain"
    assert defaults.client_id == "teambrain-mcp" and defaults.scope == "openid"
    assert defaults.static_token is None
    custom = Settings.from_env(
        {
            "TEAMBRAIN_API_URL": "https://teambrain.example.test/",
            "TEAMBRAIN_ISSUER": "https://auth.example.test/realms/teambrain/",
            "TEAMBRAIN_MCP_CREDENTIALS": str(tmp_path / "c.json"),
            "TEAMBRAIN_MCP_SCOPE": "openid offline_access",
            "TEAMBRAIN_TOKEN": "scripted",
        }
    )
    assert custom.api_url == API and custom.issuer == ISSUER
    assert custom.credentials_file == tmp_path / "c.json" and custom.scope == "openid offline_access"
    assert custom.static_token == "scripted"


@pytest.mark.parametrize(
    "url",
    ["http://teambrain.example.com", "ftp://localhost", "teambrain.example.com", "http://localhost.evil.com"],
)
def test_tokens_only_travel_over_https_or_to_this_machine(url):
    with pytest.raises(ConfigError):
        Settings.from_env({"TEAMBRAIN_API_URL": url})


def test_local_development_urls_are_allowed():
    for url in ("http://localhost:8080", "http://127.0.0.1:8080", "http://[::1]:8080", "http://core.localhost"):
        assert Settings.from_env({"TEAMBRAIN_API_URL": url}).api_url == url


def test_credentials_live_in_the_platform_config_directory():
    home = Path("/home/aadi")
    assert default_credentials_file({}, "darwin", home) == Path(
        "/home/aadi/Library/Application Support/teambrain-mcp/credentials.json"
    )
    assert default_credentials_file({}, "linux", home) == Path("/home/aadi/.config/teambrain-mcp/credentials.json")
    assert default_credentials_file({"XDG_CONFIG_HOME": "/xdg"}, "linux", home) == Path(
        "/xdg/teambrain-mcp/credentials.json"
    )
    assert default_credentials_file({"APPDATA": "C:/Users/aadi/AppData/Roaming"}, "win32", home) == Path(
        "C:/Users/aadi/AppData/Roaming/teambrain-mcp/credentials.json"
    )


def test_a_bad_setting_exits_with_a_message(monkeypatch, capsys):
    monkeypatch.setenv("TEAMBRAIN_API_URL", "http://teambrain.example.com")
    assert cli.main(["status"]) == 2
    assert "https" in capsys.readouterr().err
