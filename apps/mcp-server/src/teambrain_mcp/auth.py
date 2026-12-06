"""Signing in as the user: the OAuth 2.0 device authorization grant (RFC 8628) against Keycloak's
public `teambrain-mcp` client, a user-only credentials file holding the refresh token, and access
tokens refreshed on demand. There is no client secret and no service account: every token this
module produces is the signed-in user's own."""

from __future__ import annotations

import asyncio
import contextlib
import json
import os
import stat
import tempfile
import time
from collections.abc import Awaitable, Callable
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Protocol

import httpx

from teambrain_mcp.config import Settings, require_safe_url

DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"
LOGIN_HINT = "Run `teambrain-mcp login` to sign in to TeamBrain."


class AuthError(Exception):
    """A sign-in problem, worded for the person (or the model relaying it)."""


class LoginRequired(AuthError):
    """No usable sign-in: never signed in, signed out, or the session expired or was revoked."""


@dataclass(frozen=True)
class DeviceAuthorization:
    device_code: str
    user_code: str
    verification_uri: str
    verification_uri_complete: str | None
    expires_in: int
    interval: int


@dataclass(frozen=True)
class TokenSet:
    access_token: str
    expires_at: float
    refresh_token: str | None
    # None: the refresh token has no expiry of its own (Keycloak offline tokens)
    refresh_expires_at: float | None


@dataclass(frozen=True)
class Endpoints:
    device_authorization: str
    token: str
    revocation: str | None


class OAuthClient:
    """Talks to the identity provider only; never to core, and core never sees what it holds."""

    def __init__(self, settings: Settings, http: httpx.AsyncClient, clock: Callable[[], float] = time.time):
        self._settings = settings
        self._http = http
        self._clock = clock
        self._endpoints: Endpoints | None = None

    async def endpoints(self) -> Endpoints:
        if self._endpoints is None:
            url = f"{self._settings.issuer}/.well-known/openid-configuration"
            meta = await self._json("GET", url)
            if meta.get("issuer", "").rstrip("/") != self._settings.issuer:
                raise AuthError(f"{url} describes issuer {meta.get('issuer')!r}, not {self._settings.issuer!r}")
            device = meta.get("device_authorization_endpoint")
            token = meta.get("token_endpoint")
            if not device or not token:
                raise AuthError(f"the identity provider at {self._settings.issuer} doesn't offer device sign-in")
            revocation = meta.get("revocation_endpoint")
            for endpoint in filter(None, (device, token, revocation)):
                require_safe_url(endpoint, "identity provider endpoint")
            self._endpoints = Endpoints(device, token, revocation)
        return self._endpoints

    async def start_device_flow(self) -> DeviceAuthorization:
        endpoints = await self.endpoints()
        body = await self._json(
            "POST",
            endpoints.device_authorization,
            data={"client_id": self._settings.client_id, "scope": self._settings.scope},
        )
        try:
            return DeviceAuthorization(
                device_code=body["device_code"],
                user_code=body["user_code"],
                verification_uri=body["verification_uri"],
                verification_uri_complete=body.get("verification_uri_complete"),
                expires_in=int(body.get("expires_in", 600)),
                interval=max(1, int(body.get("interval", 5))),
            )
        except (KeyError, TypeError, ValueError):
            raise AuthError("the identity provider sent an incomplete device authorization") from None

    async def poll_device_flow(
        self,
        device: DeviceAuthorization,
        sleep: Callable[[float], Awaitable[None]] = asyncio.sleep,
        monotonic: Callable[[], float] = time.monotonic,
    ) -> TokenSet:
        """Polls until the person approves, denies or the code expires (RFC 8628 section 3.5)."""
        endpoints = await self.endpoints()
        deadline = monotonic() + device.expires_in
        interval = device.interval
        while True:
            await sleep(interval)
            if monotonic() > deadline:
                raise AuthError("The sign-in code expired before it was approved. Run `teambrain-mcp login` again.")
            try:
                response = await self._http.post(
                    endpoints.token,
                    data={
                        "grant_type": DEVICE_GRANT,
                        "device_code": device.device_code,
                        "client_id": self._settings.client_id,
                    },
                )
            except httpx.TransportError:
                continue  # a network blip while the person is still signing in: keep waiting
            if response.status_code == 200:
                return self._token_set(response)
            error = _oauth_error(response)
            if error == "authorization_pending":
                continue
            if error == "slow_down":
                interval += 5
                continue
            if error == "expired_token":
                raise AuthError("The sign-in code expired before it was approved. Run `teambrain-mcp login` again.")
            if error == "access_denied":
                raise AuthError("Sign-in was denied.")
            raise AuthError(f"Sign-in failed ({error or f'HTTP {response.status_code}'}).")

    async def refresh(self, refresh_token: str) -> TokenSet:
        endpoints = await self.endpoints()
        try:
            response = await self._http.post(
                endpoints.token,
                data={
                    "grant_type": "refresh_token",
                    "refresh_token": refresh_token,
                    "client_id": self._settings.client_id,
                },
            )
        except httpx.TransportError:
            raise AuthError(f"Can't reach the sign-in server at {self._settings.issuer}.") from None
        if response.status_code == 200:
            return self._token_set(response)
        if _oauth_error(response) == "invalid_grant":
            raise LoginRequired(f"Your TeamBrain sign-in has expired or was revoked. {LOGIN_HINT}")
        raise AuthError(f"The sign-in server refused to renew the session (HTTP {response.status_code}).")

    async def revoke(self, refresh_token: str) -> bool:
        """Ends the session at the identity provider. False if it couldn't (no endpoint, unreachable)."""
        endpoints = await self.endpoints()
        if not endpoints.revocation:
            return False
        try:
            response = await self._http.post(
                endpoints.revocation,
                data={
                    "token": refresh_token,
                    "token_type_hint": "refresh_token",
                    "client_id": self._settings.client_id,
                },
            )
        except httpx.TransportError:
            return False
        return response.status_code == 200

    def _token_set(self, response: httpx.Response) -> TokenSet:
        try:
            body = response.json()
            now = self._clock()
            refresh_in = int(body.get("refresh_expires_in") or 0)
            return TokenSet(
                access_token=body["access_token"],
                expires_at=now + int(body.get("expires_in", 60)),
                refresh_token=body.get("refresh_token"),
                refresh_expires_at=now + refresh_in if refresh_in > 0 else None,
            )
        except (KeyError, TypeError, ValueError):
            raise AuthError("the identity provider sent an unreadable token response") from None

    async def _json(self, method: str, url: str, data: dict | None = None) -> dict:
        try:
            response = await self._http.request(method, url, data=data)
        except httpx.TransportError:
            raise AuthError(f"Can't reach the sign-in server at {self._settings.issuer}.") from None
        if response.status_code != 200:
            error = _oauth_error(response)
            if error == "unauthorized_client" or error == "invalid_client":
                raise AuthError(
                    f"The identity provider doesn't allow device sign-in for client "
                    f"'{self._settings.client_id}' ({error}). Is the teambrain-mcp client set up (make seed)?"
                )
            raise AuthError(f"The sign-in server answered HTTP {response.status_code} for {url}.")
        try:
            return response.json()
        except ValueError:
            raise AuthError(f"The sign-in server sent something other than JSON for {url}.") from None


def _oauth_error(response: httpx.Response) -> str | None:
    try:
        error = response.json().get("error")
    except (ValueError, AttributeError):
        return None
    return error if isinstance(error, str) else None


@dataclass(frozen=True)
class StoredLogin:
    issuer: str
    client_id: str
    refresh_token: str
    refresh_expires_at: float | None


class CredentialStore:
    """The refresh token on disk: one JSON file, readable and writable only by this user (0600 in a
    0700 directory), replaced atomically so a crash never leaves half a file."""

    def __init__(self, path: Path):
        self.path = path

    def load(self) -> StoredLogin | None:
        try:
            info = self.path.stat()
        except FileNotFoundError:
            return None
        if os.name == "posix" and info.st_mode & (stat.S_IRWXG | stat.S_IRWXO):
            raise AuthError(
                f"{self.path} is readable by other users; refusing to use it. "
                f"Fix it with `chmod 600 {self.path}` or sign in again."
            )
        try:
            data = json.loads(self.path.read_text())
            return StoredLogin(
                issuer=data["issuer"],
                client_id=data["client_id"],
                refresh_token=data["refresh_token"],
                refresh_expires_at=data.get("refresh_expires_at"),
            )
        except (ValueError, KeyError, TypeError):
            raise LoginRequired(f"{self.path} is unreadable. {LOGIN_HINT}") from None

    def save(self, login: StoredLogin) -> None:
        self.path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        # mkstemp creates the file 0600 (owner only) before anything is written to it
        fd, tmp = tempfile.mkstemp(dir=self.path.parent, prefix=".credentials-", suffix=".tmp")
        try:
            with os.fdopen(fd, "w") as f:
                json.dump(asdict(login), f)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, self.path)
        except BaseException:
            with contextlib.suppress(FileNotFoundError):
                os.unlink(tmp)
            raise

    def delete(self) -> bool:
        try:
            self.path.unlink()
            return True
        except FileNotFoundError:
            return False


class TokenProvider(Protocol):
    """Where core requests get their bearer token. Implementations only ever return the user's own."""

    renewable: bool

    async def access_token(self) -> str: ...

    def invalidate(self) -> None: ...


class StaticToken:
    """TEAMBRAIN_TOKEN, for scripts and development: used as is, never refreshed."""

    renewable = False

    def __init__(self, token: str):
        self._token = token

    async def access_token(self) -> str:
        return self._token

    def invalidate(self) -> None:
        pass


class RefreshingTokens:
    """Access tokens from the stored refresh token, renewed shortly before they expire (Keycloak
    access tokens live 300 s). Only the access token is kept in memory; a rotated refresh token is
    written back to the credentials file."""

    renewable = True

    def __init__(
        self,
        settings: Settings,
        oauth: OAuthClient,
        store: CredentialStore,
        clock: Callable[[], float] = time.time,
        margin: float = 30.0,
    ):
        self._settings = settings
        self._oauth = oauth
        self._store = store
        self._clock = clock
        self._margin = margin
        self._lock = asyncio.Lock()
        self._token: str | None = None
        self._expires_at = 0.0

    async def access_token(self) -> str:
        async with self._lock:
            if self._token and self._clock() < self._expires_at - self._margin:
                return self._token
            login = self._store.load()
            if login is None:
                raise LoginRequired(f"Not signed in. {LOGIN_HINT}")
            if login.issuer != self._settings.issuer or login.client_id != self._settings.client_id:
                raise LoginRequired(
                    f"The saved sign-in is for {login.issuer} ({login.client_id}), but this server is configured "
                    f"for {self._settings.issuer} ({self._settings.client_id}). {LOGIN_HINT}"
                )
            if login.refresh_expires_at is not None and self._clock() >= login.refresh_expires_at:
                raise LoginRequired(f"Your TeamBrain sign-in has expired. {LOGIN_HINT}")
            tokens = await self._oauth.refresh(login.refresh_token)
            if tokens.refresh_token and tokens.refresh_token != login.refresh_token:
                self._store.save(
                    StoredLogin(login.issuer, login.client_id, tokens.refresh_token, tokens.refresh_expires_at)
                )
            self._token = tokens.access_token
            self._expires_at = tokens.expires_at
            return self._token

    def invalidate(self) -> None:
        self._token = None
        self._expires_at = 0.0


def token_provider(settings: Settings, auth_http: httpx.AsyncClient) -> TokenProvider:
    """TEAMBRAIN_TOKEN wins when set; otherwise the sign-in saved by `teambrain-mcp login`."""
    if settings.static_token:
        return StaticToken(settings.static_token)
    return RefreshingTokens(settings, OAuthClient(settings, auth_http), CredentialStore(settings.credentials_file))
