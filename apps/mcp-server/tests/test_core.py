"""Calls to core: the user's token and nothing else, and errors mapped to clear messages."""

from __future__ import annotations

import httpx
import pytest
import respx
from conftest import API, DISCOVERY, ISSUER, OIDC, http, run

from teambrain_mcp.auth import CredentialStore, OAuthClient, RefreshingTokens, StaticToken, StoredLogin
from teambrain_mcp.core import (
    BadRequest,
    CoreClient,
    Forbidden,
    NotFound,
    NotSignedIn,
    RateLimited,
    TeamBrainError,
    Unavailable,
)


async def get(response, tokens=None, path="/api/v1/me"):
    with respx.mock() as mock:
        route = mock.get(f"{API}{path}").mock(return_value=response)
        async with http() as client:
            try:
                return await CoreClient(API, tokens or StaticToken("user-token"), client).get(path), route
            except TeamBrainError as e:
                return e, route


@pytest.mark.parametrize(
    ("response", "error", "text"),
    [
        (httpx.Response(401), NotSignedIn, "TEAMBRAIN_TOKEN"),
        (httpx.Response(403, json={"detail": "no TeamBrain user for this token"}), Forbidden, "active TeamBrain user"),
        (httpx.Response(404, json={"detail": "document not found"}), NotFound, "Not found"),
        (httpx.Response(429, json={"detail": "too many requests"}), RateLimited, "wait a minute"),
        (httpx.Response(400, json={"detail": "q must be 1-500 characters"}), BadRequest, "q must be 1-500 characters"),
        (httpx.Response(500, json={"detail": "unexpected", "errorId": "req-42"}), Unavailable, "req-42"),
        (httpx.Response(302, headers={"Location": "https://elsewhere.example.test/"}), Unavailable, "redirect"),
        (httpx.Response(200, text="<html>"), Unavailable, "can't read"),
    ],
)
def test_errors_are_mapped_to_messages_the_model_can_relay(response, error, text):
    result, route = run(get(response))
    assert isinstance(result, error) and text in str(result)
    # a redirect is never followed (the bearer token stays with core)
    assert route.call_count == 1


def test_unreachable_and_slow_core():
    async def go(side_effect):
        with respx.mock() as mock:
            mock.get(f"{API}/api/v1/me").mock(side_effect=side_effect)
            async with http() as client:
                with pytest.raises(Unavailable) as e:
                    await CoreClient(API, StaticToken("t"), client).get("/api/v1/me")
                return str(e.value)

    assert API in run(go(httpx.ConnectError("refused")))
    assert "in time" in run(go(httpx.ReadTimeout("slow")))


def test_list_parameters_repeat_and_empty_ones_are_dropped():
    async def go():
        with respx.mock() as mock:
            route = mock.get(f"{API}/api/v1/search").respond(json={"results": []})
            async with http() as client:
                await CoreClient(API, StaticToken("t"), client).get(
                    "/api/v1/search", {"q": "kafka", "source": ["jira", "slack"], "type": [], "author": None}
                )
            return route.calls.last.request.url

    url = run(go())
    assert url.params.multi_items() == [("q", "kafka"), ("source", "jira"), ("source", "slack")]


def test_the_server_forwards_the_users_token_and_never_another_credential(settings, clock):
    """Core gets exactly `Bearer <the user's access token>`; the refresh token only ever goes to
    the identity provider's token endpoint; no request carries a client secret or basic auth."""
    store = CredentialStore(settings.credentials_file)
    store.save(StoredLogin(ISSUER, "teambrain-mcp", "user-refresh-token", None))

    async def go():
        with respx.mock() as mock:
            mock.get(f"{ISSUER}/.well-known/openid-configuration").respond(json=DISCOVERY)
            mock.post(f"{OIDC}/token").respond(
                json={"access_token": "user-access-token", "expires_in": 300, "refresh_token": "user-refresh-token"}
            )
            mock.get(f"{API}/api/v1/me").respond(json={"email": "aadi.naik@kayzen.tech"})
            mock.get(f"{API}/api/v1/search").respond(json={"results": []})
            async with http() as core_http, http() as auth_http:
                tokens = RefreshingTokens(settings, OAuthClient(settings, auth_http, clock), store, clock)
                core = CoreClient(API, tokens, core_http)
                await core.get("/api/v1/me")
                await core.get("/api/v1/search", {"q": "x"})
            return list(mock.calls)

    calls = run(go())
    core_calls = [c.request for c in calls if c.request.url.host == "teambrain.example.test"]
    idp_calls = [c.request for c in calls if c.request.url.host == "auth.example.test"]
    assert len(core_calls) == 2 and len(idp_calls) == 2
    assert len(calls) == len(core_calls) + len(idp_calls)
    for request in core_calls:
        assert request.headers["authorization"] == "Bearer user-access-token"
        assert "cookie" not in request.headers
        everything = str(request.url) + str(dict(request.headers)) + request.content.decode()
        assert "user-refresh-token" not in everything
    for request in idp_calls:
        assert "authorization" not in request.headers
        assert "user-access-token" not in str(request.url) + request.content.decode()


def test_a_rejected_access_token_is_renewed_once_then_reported(settings, clock):
    store = CredentialStore(settings.credentials_file)
    store.save(StoredLogin(ISSUER, "teambrain-mcp", "r0", None))

    async def go(core_responses):
        with respx.mock() as mock:
            mock.get(f"{ISSUER}/.well-known/openid-configuration").respond(json=DISCOVERY)
            refresh = mock.post(f"{OIDC}/token").mock(
                side_effect=[
                    httpx.Response(200, json={"access_token": f"a{i}", "expires_in": 300, "refresh_token": "r0"})
                    for i in range(1, 4)
                ]
            )
            me = mock.get(f"{API}/api/v1/me").mock(side_effect=core_responses)
            async with http() as core_http, http() as auth_http:
                tokens = RefreshingTokens(settings, OAuthClient(settings, auth_http, clock), store, clock)
                try:
                    result = await CoreClient(API, tokens, core_http).get("/api/v1/me")
                except TeamBrainError as e:
                    result = e
            return result, refresh.call_count, [c.request.headers["authorization"] for c in me.calls]

    # revoked early: one renewal, then it works
    result, refreshes, sent = run(go([httpx.Response(401), httpx.Response(200, json={"email": "x"})]))
    assert result == {"email": "x"} and refreshes == 2 and sent == ["Bearer a1", "Bearer a2"]
    # still rejected after renewing: tell the person to sign in again, don't loop
    result, refreshes, sent = run(go([httpx.Response(401), httpx.Response(401)]))
    assert isinstance(result, NotSignedIn) and "teambrain-mcp login" in str(result)
    assert refreshes == 2 and len(sent) == 2


def test_not_signed_in_never_calls_core(settings, clock):
    async def go():
        with respx.mock():
            async with http() as core_http, http() as auth_http:
                store = CredentialStore(settings.credentials_file)
                tokens = RefreshingTokens(settings, OAuthClient(settings, auth_http, clock), store, clock)
                await CoreClient(API, tokens, core_http).get("/api/v1/me")

    with pytest.raises(NotSignedIn, match="teambrain-mcp login"):
        run(go())
