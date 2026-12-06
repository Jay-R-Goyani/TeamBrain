"""The only way this server reaches TeamBrain: core's employee REST API, with the user's bearer
token on every request. Core decides what that user may see (tenant and user from the token,
permission filters, late checks); nothing here filters, caches or widens anything."""

from __future__ import annotations

from typing import Any

import httpx

from teambrain_mcp.auth import LOGIN_HINT, AuthError, TokenProvider


class TeamBrainError(Exception):
    """A failed call, worded so the model can relay it to the person."""


class NotSignedIn(TeamBrainError):
    pass


class NotFound(TeamBrainError):
    pass


class Forbidden(TeamBrainError):
    pass


class RateLimited(TeamBrainError):
    pass


class BadRequest(TeamBrainError):
    pass


class Unavailable(TeamBrainError):
    pass


class CoreClient:
    def __init__(self, api_url: str, tokens: TokenProvider, http: httpx.AsyncClient):
        self._api_url = api_url.rstrip("/")
        self._tokens = tokens
        self._http = http

    async def get(self, path: str, params: dict[str, Any] | None = None) -> Any:
        return await self._request("GET", path, params=_drop_empty(params))

    async def post(self, path: str, body: dict[str, Any], timeout: float | None = None) -> Any:
        return await self._request("POST", path, json=_drop_empty(body), timeout=timeout)

    async def _request(self, method: str, path: str, timeout: float | None = None, **kwargs: Any) -> Any:
        extra = {} if timeout is None else {"timeout": timeout}
        for attempt in (1, 2):
            try:
                token = await self._tokens.access_token()
            except AuthError as e:
                raise NotSignedIn(str(e)) from None
            try:
                response = await self._http.request(
                    method,
                    self._api_url + path,
                    headers={"Authorization": f"Bearer {token}", "Accept": "application/json"},
                    follow_redirects=False,
                    **extra,
                    **kwargs,
                )
            except httpx.TimeoutException:
                raise Unavailable("TeamBrain didn't answer in time; try again.") from None
            except httpx.TransportError:
                raise Unavailable(f"Can't reach TeamBrain at {self._api_url}.") from None
            # a token revoked or expired early (clock skew): renew once, then give up
            if response.status_code == 401 and attempt == 1 and self._tokens.renewable:
                self._tokens.invalidate()
                continue
            return self._result(response)
        raise AssertionError("unreachable")

    def _result(self, response: httpx.Response) -> Any:
        status = response.status_code
        if 200 <= status < 300:
            if not response.content:
                return None
            try:
                return response.json()
            except ValueError:
                raise Unavailable("TeamBrain sent a response this server can't read.") from None
        if status == 401:
            if self._tokens.renewable:
                raise NotSignedIn(f"TeamBrain didn't accept your sign-in. {LOGIN_HINT}")
            raise NotSignedIn("TeamBrain rejected TEAMBRAIN_TOKEN (expired or invalid); set a fresh one.")
        if status == 403:
            raise Forbidden(
                "TeamBrain refused this for your account: the sign-in doesn't map to an active TeamBrain user "
                "(or the teambrain-mcp client isn't enabled in TEAMBRAIN_USER_CLIENTS)."
            )
        if status == 404:
            raise NotFound("Not found.")
        if status == 429:
            raise RateLimited("TeamBrain's rate limit for your account was reached; wait a minute and try again.")
        if status == 400:
            detail = _problem(response).get("detail") or "invalid request"
            raise BadRequest(f"TeamBrain rejected the request: {str(detail)[:200]}")
        if 300 <= status < 400:
            raise Unavailable("TeamBrain answered with a redirect; check TEAMBRAIN_API_URL.")
        error_id = _problem(response).get("errorId")
        suffix = f" (error id {str(error_id)[:64]})" if error_id else ""
        raise Unavailable(f"TeamBrain had a problem answering (HTTP {status}){suffix}; try again later.")


def _problem(response: httpx.Response) -> dict:
    try:
        body = response.json()
    except ValueError:
        return {}
    return body if isinstance(body, dict) else {}


def _drop_empty(values: dict[str, Any] | None) -> dict[str, Any] | None:
    if values is None:
        return None
    return {k: v for k, v in values.items() if v is not None and v != []}
