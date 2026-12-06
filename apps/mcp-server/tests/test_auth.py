"""Device sign-in, token refresh and the credentials file."""

from __future__ import annotations

import asyncio
import json
import os
import stat
from urllib.parse import parse_qs

import httpx
import pytest
import respx
from conftest import DISCOVERY, ISSUER, OIDC, Clock, http, run

from teambrain_mcp.auth import (
    DEVICE_GRANT,
    AuthError,
    CredentialStore,
    DeviceAuthorization,
    LoginRequired,
    OAuthClient,
    RefreshingTokens,
    StoredLogin,
)
from teambrain_mcp.config import ConfigError

DEVICE = DeviceAuthorization("dev-code", "ABCD-EFGH", f"{ISSUER}/device", f"{ISSUER}/device?user_code=X", 600, 5)


def form(request: httpx.Request) -> dict[str, str]:
    return {k: v[0] for k, v in parse_qs(request.content.decode()).items()}


def token_response(access="access-1", refresh="refresh-1", expires_in=300, refresh_expires_in=1800):
    return httpx.Response(
        200,
        json={
            "access_token": access,
            "expires_in": expires_in,
            "refresh_token": refresh,
            "refresh_expires_in": refresh_expires_in,
            "token_type": "Bearer",
        },
    )


def oauth_error(code: str, status: int = 400):
    return httpx.Response(status, json={"error": code})


class FakeTime:
    """Sleeps advance a monotonic clock instead of waiting."""

    def __init__(self):
        self.now = 0.0
        self.sleeps: list[float] = []

    async def sleep(self, seconds: float) -> None:
        self.sleeps.append(seconds)
        self.now += seconds

    def monotonic(self) -> float:
        return self.now


async def poll(settings, responses, device=DEVICE):
    time = FakeTime()
    with respx.mock(assert_all_called=False) as mock:
        mock.get(f"{ISSUER}/.well-known/openid-configuration").respond(json=DISCOVERY)
        token = mock.post(f"{OIDC}/token").mock(side_effect=responses)
        async with http() as client:
            try:
                result = await OAuthClient(settings, client).poll_device_flow(device, time.sleep, time.monotonic)
            except AuthError as e:
                result = e
    return result, time, token


# --- device flow -----------------------------------------------------------------------------------


def test_device_flow_starts_with_the_public_client_and_scope_only(settings):
    with respx.mock() as mock:
        mock.get(f"{ISSUER}/.well-known/openid-configuration").respond(json=DISCOVERY)
        route = mock.post(f"{OIDC}/auth/device").respond(
            json={
                "device_code": "dev-code",
                "user_code": "ABCD-EFGH",
                "verification_uri": f"{ISSUER}/device",
                "verification_uri_complete": f"{ISSUER}/device?user_code=ABCD-EFGH",
                "expires_in": 600,
                "interval": 5,
            }
        )

        async def start():
            async with http() as client:
                return await OAuthClient(settings, client).start_device_flow()

        device = run(start())
    assert form(route.calls.last.request) == {"client_id": "teambrain-mcp", "scope": "openid"}
    assert "authorization" not in route.calls.last.request.headers  # no client secret, no basic auth
    assert device.user_code == "ABCD-EFGH" and device.interval == 5 and device.expires_in == 600


def test_polling_waits_through_pending_and_slows_down_when_asked(settings):
    tokens, time, route = run(
        poll(
            settings,
            [
                oauth_error("authorization_pending"),
                oauth_error("slow_down"),
                oauth_error("authorization_pending"),
                token_response(),
            ],
        )
    )
    assert tokens.access_token == "access-1" and tokens.refresh_token == "refresh-1"
    # waits the interval before every poll, and 5 s longer after slow_down (RFC 8628 3.5)
    assert time.sleeps == [5, 5, 10, 10]
    assert all(
        form(c.request) == {"grant_type": DEVICE_GRANT, "device_code": "dev-code", "client_id": "teambrain-mcp"}
        for c in route.calls
    )


def test_polling_keeps_waiting_through_a_network_blip(settings):
    tokens, _, route = run(poll(settings, [httpx.ConnectError("down"), token_response()]))
    assert tokens.access_token == "access-1" and route.call_count == 2


@pytest.mark.parametrize(
    ("error", "message"),
    [("expired_token", "expired"), ("access_denied", "denied"), ("invalid_client", "invalid_client")],
)
def test_polling_stops_on_a_final_error(settings, error, message):
    result, _, route = run(poll(settings, [oauth_error(error)]))
    assert isinstance(result, AuthError) and message in str(result)
    assert route.call_count == 1


def test_polling_gives_up_when_the_code_has_expired(settings):
    short = DeviceAuthorization("dev-code", "X", f"{ISSUER}/device", None, expires_in=12, interval=5)
    result, time, route = run(poll(settings, [oauth_error("authorization_pending")] * 10, device=short))
    assert isinstance(result, AuthError) and "expired" in str(result)
    assert route.call_count == 2 and time.now == 15


def test_discovery_must_describe_the_configured_issuer(settings):
    with respx.mock() as mock:
        mock.get(f"{ISSUER}/.well-known/openid-configuration").respond(
            json={**DISCOVERY, "issuer": "https://evil.example.test/realms/teambrain"}
        )

        async def start():
            async with http() as client:
                await OAuthClient(settings, client).start_device_flow()

        with pytest.raises(AuthError, match="not 'https://auth.example.test"):
            run(start())


def test_tokens_never_go_to_plain_http_endpoints(settings):
    with respx.mock() as mock:
        mock.get(f"{ISSUER}/.well-known/openid-configuration").respond(
            json={**DISCOVERY, "token_endpoint": "http://auth.example.test/token"}
        )

        async def endpoints():
            async with http() as client:
                await OAuthClient(settings, client).endpoints()

        with pytest.raises(ConfigError, match="https"):
            run(endpoints())


# --- refresh ---------------------------------------------------------------------------------------


def saved(settings, refresh="refresh-0", expires_at=None, issuer=ISSUER) -> CredentialStore:
    store = CredentialStore(settings.credentials_file)
    store.save(StoredLogin(issuer, "teambrain-mcp", refresh, expires_at))
    return store


async def tokens_at(provider: RefreshingTokens, clock: Clock, times: list[float]) -> list[str]:
    out = []
    for t in times:
        clock.now = t
        out.append(await provider.access_token())
    return out


def test_access_tokens_are_reused_until_shortly_before_they_expire(settings, clock):
    store = saved(settings)
    with respx.mock() as mock:
        mock.get(f"{ISSUER}/.well-known/openid-configuration").respond(json=DISCOVERY)
        route = mock.post(f"{OIDC}/token").mock(
            side_effect=[token_response("access-1", "refresh-1"), token_response("access-2", "refresh-2")]
        )

        async def go():
            async with http() as client:
                provider = RefreshingTokens(settings, OAuthClient(settings, client, clock), store, clock)
                start = clock.now
                # 300 s tokens, renewed 30 s early
                return await tokens_at(provider, clock, [start, start + 200, start + 269, start + 271])

        assert run(go()) == ["access-1", "access-1", "access-1", "access-2"]
    assert [form(c.request) for c in route.calls] == [
        {"grant_type": "refresh_token", "refresh_token": "refresh-0", "client_id": "teambrain-mcp"},
        {"grant_type": "refresh_token", "refresh_token": "refresh-1", "client_id": "teambrain-mcp"},
    ]
    # a rotated refresh token is saved; access tokens never are
    assert store.load().refresh_token == "refresh-2"
    assert "access" not in settings.credentials_file.read_text()


def test_concurrent_calls_share_one_refresh(settings, clock):
    store = saved(settings)
    with respx.mock() as mock:
        mock.get(f"{ISSUER}/.well-known/openid-configuration").respond(json=DISCOVERY)
        route = mock.post(f"{OIDC}/token").respond(json=token_response().json())

        async def go():
            async with http() as client:
                provider = RefreshingTokens(settings, OAuthClient(settings, client, clock), store, clock)
                return await asyncio.gather(*(provider.access_token() for _ in range(5)))

        assert run(go()) == ["access-1"] * 5
    assert route.call_count == 1


def test_a_revoked_or_expired_session_asks_for_login(settings, clock):
    store = saved(settings)
    with respx.mock() as mock:
        mock.get(f"{ISSUER}/.well-known/openid-configuration").respond(json=DISCOVERY)
        mock.post(f"{OIDC}/token").mock(return_value=oauth_error("invalid_grant"))

        async def go():
            async with http() as client:
                await RefreshingTokens(settings, OAuthClient(settings, client, clock), store, clock).access_token()

        with pytest.raises(LoginRequired, match="teambrain-mcp login"):
            run(go())


def test_a_refresh_token_past_its_expiry_isnt_even_sent(settings, clock):
    store = saved(settings, expires_at=clock.now - 1)
    with respx.mock():  # any request would fail the test

        async def go():
            async with http() as client:
                await RefreshingTokens(settings, OAuthClient(settings, client, clock), store, clock).access_token()

        with pytest.raises(LoginRequired, match="expired"):
            run(go())


def test_a_sign_in_for_another_issuer_is_never_sent_to_this_one(settings, clock):
    store = saved(settings, issuer="https://other.example.test/realms/x")
    with respx.mock():

        async def go():
            async with http() as client:
                await RefreshingTokens(settings, OAuthClient(settings, client, clock), store, clock).access_token()

        with pytest.raises(LoginRequired, match="other.example.test"):
            run(go())


def test_not_signed_in(settings, clock):
    with respx.mock():

        async def go():
            async with http() as client:
                store = CredentialStore(settings.credentials_file)
                await RefreshingTokens(settings, OAuthClient(settings, client, clock), store, clock).access_token()

        with pytest.raises(LoginRequired, match="Not signed in"):
            run(go())


# --- credentials file ------------------------------------------------------------------------------


@pytest.mark.skipif(os.name != "posix", reason="POSIX permissions")
def test_credentials_file_is_private_to_the_user(settings):
    store = saved(settings)
    assert stat.S_IMODE(store.path.stat().st_mode) == 0o600
    assert stat.S_IMODE(store.path.parent.stat().st_mode) == 0o700
    assert json.loads(store.path.read_text())["refresh_token"] == "refresh-0"
    assert [p.name for p in store.path.parent.iterdir()] == ["credentials.json"]  # no temp files left


@pytest.mark.skipif(os.name != "posix", reason="POSIX permissions")
def test_a_credentials_file_others_can_read_is_refused(settings):
    store = saved(settings)
    store.path.chmod(0o644)
    with pytest.raises(AuthError, match="chmod 600"):
        store.load()


def test_revoke_sends_the_refresh_token_to_the_revocation_endpoint_only(settings):
    with respx.mock() as mock:
        mock.get(f"{ISSUER}/.well-known/openid-configuration").respond(json=DISCOVERY)
        route = mock.post(f"{OIDC}/revoke").respond(200)

        async def go():
            async with http() as client:
                return await OAuthClient(settings, client).revoke("refresh-0")

        assert run(go()) is True
    assert form(route.calls.last.request) == {
        "token": "refresh-0",
        "token_type_hint": "refresh_token",
        "client_id": "teambrain-mcp",
    }
